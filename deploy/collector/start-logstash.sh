#!/bin/sh
set -eu
if [ -n "${COLLECTOR_ELASTICSEARCH_USERNAME:-}" ] || [ -n "${COLLECTOR_ELASTICSEARCH_PASSWORD:-}" ]; then
    case "${COLLECTOR_ELASTICSEARCH_USERNAME:-}" in
        ''|*:*) echo 'HTTP Basic requires an Elasticsearch username without a colon.' >&2; exit 1 ;;
    esac
    if [ -z "${COLLECTOR_ELASTICSEARCH_PASSWORD:-}" ] || [ -n "${COLLECTOR_ELASTIC_AUTHORIZATION:-}" ]; then
        echo 'Configure either an Elasticsearch username and password or an Authorization header.' >&2
        exit 1
    fi
    basic=$(printf '%s:%s' "$COLLECTOR_ELASTICSEARCH_USERNAME" "$COLLECTOR_ELASTICSEARCH_PASSWORD" | base64 -w0)
    export COLLECTOR_ELASTIC_AUTHORIZATION="Basic $basic"
fi
prefix=${CONTROL_ELASTICSEARCH_INDEX_PREFIX:-zooway}
case "$prefix" in [!a-z]*|*[!a-z0-9-]*|'') echo 'Invalid Elasticsearch index prefix' >&2; exit 1 ;; esac
[ "${#prefix}" -le 80 ] || exit 1
analyzer=${CONTROL_ELASTICSEARCH_TEXT_ANALYZER:-standard}
case "$analyzer" in [!a-z]*|*[!a-z0-9_-]*|'') echo 'Invalid CONTROL_ELASTICSEARCH_TEXT_ANALYZER' >&2; exit 1 ;; esac
[ "${#analyzer}" -le 64 ] || exit 1
validate_count() {
    case "$2" in ''|*[!0-9]*|0[0-9]*|???*) echo "Invalid $1" >&2; exit 1 ;; esac
    if [ "$2" -lt "$3" ] || [ "$2" -gt "$4" ]; then echo "$1 must be in $3..$4" >&2; exit 1; fi
}
primary_count() {
    case "$1" in
        inference) printf '%s' "${CONTROL_ELASTICSEARCH_INFERENCE_SHARDS-1}" ;;
        archive) printf '%s' "${CONTROL_ELASTICSEARCH_ARCHIVE_SHARDS-1}" ;;
        audit) printf '%s' "${CONTROL_ELASTICSEARCH_AUDIT_SHARDS-1}" ;;
        requests) printf '%s' "${CONTROL_ELASTICSEARCH_REQUESTS_SHARDS-1}" ;;
        customer-rates) printf '%s' "${CONTROL_ELASTICSEARCH_CUSTOMER_RATES_SHARDS-1}" ;;
        state) printf 1 ;;
    esac
}
for family in inference archive audit requests customer-rates; do
    validate_count "$family primary shards" "$(primary_count "$family")" 1 64
done
replicas=
if [ -n "${CONTROL_ELASTICSEARCH_REPLICAS:-}" ]; then
    validate_count CONTROL_ELASTICSEARCH_REPLICAS "$CONTROL_ELASTICSEARCH_REPLICAS" 0 8
    replicas=",\"index.number_of_replicas\":$CONTROL_ELASTICSEARCH_REPLICAS"
fi
config=/usr/share/logstash/config
template=$(mktemp)
mapping=$(mktemp)
groups=$(mktemp)
trap 'rm -f "$template" "$mapping" "$groups"' EXIT
sed "s/zooway/$prefix/g" "$config/collector-template.json" > "$template"
install_resource() {
    curl --silent --show-error --fail --retry 12 --retry-connrefused --retry-delay 2 --connect-timeout 3 --max-time 15 \
        -H "Authorization: ${COLLECTOR_ELASTIC_AUTHORIZATION:-}" -H 'Content-Type: application/json' \
        -X PUT --data-binary "@$2" "${COLLECTOR_ELASTICSEARCH_URL%/}/$1" > /dev/null
}
render_analyzer() {
    # sed streams this bundled JSON once. Both mapping files use one fixed ASCII placeholder; every
    # failed match checks at most its 17 bytes. A second shell scanner or prefix trie adds no other match.
    sed "s/__TEXT_ANALYZER__/$analyzer/g" "$1"
}
install_resource "_ingest/pipeline/$prefix-observation-clock" "$config/collector-pipeline.json"
install_resource "_scripts/$prefix-legacy-day" "$config/collector-legacy-day.json"
keyword=${CONTROL_INFERENCE_KEYWORD_SEARCH:-true}
if [ "${CONTROL_INFERENCE_CAPTURE:-answer}" = none ]; then keyword=false; fi
if [ "$keyword" = true ]; then
    printf '%s' '{"template":{"mappings":' > "$mapping"
    render_analyzer "$config/collector-keyword.json" >> "$mapping"
    printf '%s' '}}' >> "$mapping"
else
    printf '%s' '{"template":{}}' > "$mapping"
fi
install_resource "_component_template/$prefix-collector-keyword" "$mapping"
install_resource "_component_template/$prefix-collector-common" "$template"
for family in inference archive audit requests customer-rates state; do
    count=$(primary_count "$family")
    pattern="$prefix-$family-*"
    components="\"$prefix-collector-common\""
    case "$family" in
        inference) components="$components,\"$prefix-collector-keyword\"" ;;
        state) pattern="$prefix-state" ;;
    esac
    printf '{"index_patterns":["%s"],"priority":210,"composed_of":[%s],"template":{"settings":{"index.number_of_shards":%s%s}}}' \
        "$pattern" "$components" "$count" "$replicas" > "$mapping"
    install_resource "_index_template/$prefix-$family" "$mapping"
done
indices="$prefix-inference-*,$prefix-inference"
options="allow_no_indices=true&ignore_unavailable=true"
printf '%s' '{"properties":{"scanBody":{"type":"boolean"},"bodyPhraseReady":{"type":"boolean"},"deltaValuesIndexed":{"type":"boolean"}}}' > "$mapping"
install_resource "$indices/_mapping?$options" "$mapping"
if [ "$keyword" = true ]; then
    status=$(curl --silent --show-error --connect-timeout 3 --max-time 15 --output "$mapping" --write-out '%{http_code}' \
        -H "Authorization: ${COLLECTOR_ELASTIC_AUTHORIZATION:-}" "${COLLECTOR_ELASTICSEARCH_URL%/}/$indices/_mapping/field/logText,bodyPhrase?$options")
    case "$status" in
        200) ;;
        404) printf '%s' '{}' > "$mapping" ;;
        *) echo "Could not read existing keyword mappings (HTTP $status)" >&2; exit 1 ;;
    esac
    # Elasticsearch cannot change the type or analyzer of a mapped field. Group only indices that need updating.
    if [ "$(cat "$mapping")" != '{}' ]; then
        /usr/share/logstash/bin/ruby -rjson -e '
            indices = JSON.parse(File.read(ARGV.first)).reject { |_, index| index.fetch("mappings").key?("bodyPhrase") }
            indices.group_by { |_, i| i.dig("mappings", "logText", "mapping", "logText", "type") == "wildcard" }.each do |legacy, group|
              puts [legacy ? "collector-keyword-legacy" : "collector-keyword", group.map(&:first).join(",")].join(" ")
            end' "$mapping" > "$groups"
        while read -r resource names; do
            render_analyzer "$config/$resource.json" > "$mapping"
            install_resource "$names/_mapping?$options" "$mapping"
        done < "$groups"
    fi
fi
rm -f "$template" "$mapping" "$groups"
trap - EXIT
exec /usr/local/bin/docker-entrypoint "$@"
