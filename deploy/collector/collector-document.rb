require "base64"
require "digest"
require "java"
require "net/http"
require "uri"

def register(params)
  @keyword = ENV.fetch("CONTROL_INFERENCE_KEYWORD_SEARCH", "true") == "true"
  @delta_json = Java::ComFasterxmlJacksonCore::JsonFactory.new
  @prefix_bytes = 257 * 4  # 256 keyword scalars plus a UTF-8 character split across writes.
  @zone = java.time.ZoneId.systemDefault
  @trace_days = 30
  @archive_heads = %w[schemaVersion service requestId attemptId teamId userId keyId api kind frame contentType filename timestamp capturedAt occurredMicros archiveId]
  @inference_kinds = %w[chat_requesting gateway_error_response sse_answer sse_chunk received_no_stream_info send_to_provider send_to_provider_delta protocol_error_response]
  @duration = retention(ENV.fetch("CONTROL_INFERENCE_RETENTION", "30d"))
  @capture = ENV.fetch("CONTROL_INFERENCE_CAPTURE", "answer")
  raise ArgumentError, "invalid CONTROL_INFERENCE_CAPTURE" unless %w[answer raw-frames full errors-only none].include?(@capture)
  @prefix = ENV.fetch("CONTROL_ELASTICSEARCH_INDEX_PREFIX", "zooway")
  @base = ENV.fetch("COLLECTOR_ELASTICSEARCH_URL").delete_suffix("/")
  @legacy_days = [32, @duration.toDays + 2].max
end

# Spring accepts ISO-8601 and compact durations for this setting. The collector uses the same units.
def retention(setting)
  return java.time.Duration.parse(setting.upcase) if setting.upcase.start_with?("P")
  units = {"ns" => 1, "us" => 1000, "ms" => 1000000, "s" => 1000000000,
           "m" => 60000000000, "h" => 3600000000000, "d" => 86400000000000}
  unit = units.keys.find { |u| setting.end_with?(u) }
  amount = unit ? Integer(setting[0...-unit.length], 10) * units.fetch(unit) : Integer(setting, 10) * units.fetch("ms")
  raise ArgumentError, "positive inference retention required" unless amount > 0
  java.time.Duration.ofNanos(amount)
end

def identity(fields)
  Digest::SHA256.hexdigest(LogStash::Json.dump(fields))
end

def request_time(value)
  return nil unless value && value.bytesize == 36 && value[14] == "7"
  uuid = java.util.UUID.fromString(value)
  return nil unless uuid.variant == 2 && uuid.toString == value
  java.time.Instant.ofEpochMilli((uuid.getMostSignificantBits >> 16) & 0xffff_ffff_ffff)
rescue java.lang.IllegalArgumentException
  nil
end

def output(doc, id, suffix, date)
  doc["collectorId"] = id
  result = LogStash::Event.new(doc)
  result.set("[@metadata][id]", id)
  result.set("[@metadata][suffix]", suffix + "-" + date.to_s)
  result
end

# A pre-UUIDv7 spool can have no shared start clock. Only those request IDs need a cross-Pod binding.
# The 256 state buckets prune expired bindings and return the first writer's date. A failed ES request
# keeps this event in the persistent queue while independent billing continues directly to Control.
def legacy_date(request, suggested, today)
  key = Digest::SHA256.hexdigest(request)
  uri = URI.parse("#{@base}/#{@prefix}-state/_update/day-#{key[0,2]}?retry_on_conflict=16&_source_includes=days.#{key}")
  post = Net::HTTP::Post.new(uri)
  post["Content-Type"] = "application/json"
  post["Authorization"] = ENV["COLLECTOR_ELASTIC_AUTHORIZATION"] unless ENV["COLLECTOR_ELASTIC_AUTHORIZATION"].to_s.empty?
  payload = {"key" => key, "day" => suggested.to_s, "today" => today.toEpochDay, "until" => today.toEpochDay + @legacy_days}
  post.body = LogStash::Json.dump("scripted_upsert" => true, "script" => {"id" => "#{@prefix}-legacy-day", "params" => payload},
                                  "upsert" => {"days" => {}, "swept" => today.toEpochDay})
  loop do
    begin
      response = Net::HTTP.start(uri.host, uri.port, use_ssl: uri.scheme == "https", open_timeout: 3, read_timeout: 4) { |client| client.request(post) }
      if response.is_a?(Net::HTTPSuccess)
        day = LogStash::Json.load(response.body).dig("get", "_source", "days", key, "date")
        return java.time.LocalDate.parse(day) if day
      end
    rescue IOError, SystemCallError, Timeout::Error
      # Retried below with the same logical ID and date.
    end
    sleep 1
  end
end

def filter(event)
  line = event.get("message")
  stream = event.get("[fields][log_stream]")
  return [] if stream == "inference" && @capture == "none"
  doc = LogStash::Json.load(line)
  raise ArgumentError unless doc["schemaVersion"] == 2 && %w[gateway protocol].include?(doc["service"])
  at = java.time.Instant.parse(doc.fetch("timestamp"))
  now = java.time.Instant.now
  today = now.atZone(@zone).toLocalDate
  raise ArgumentError if at.compareTo(today.plusDays(3).atStartOfDay(@zone).toInstant) >= 0
  return [] if stream == "trace" && at.isBefore(today.minusDays(@trace_days - 1).atStartOfDay(@zone).toInstant)
  return [] if stream == "inference" && !%w[archive_piece sse_block].include?(doc["event"]) && at.isBefore(now.minus(@duration))
  captured = doc["startedAt"] ? java.time.Instant.parse(doc["startedAt"]) : at
  anchor = request_time(doc["requestId"])
  date = (anchor || captured).atZone(@zone).toLocalDate
  date = legacy_date(doc["requestId"], date, today) if anchor.nil? && doc["requestId"]
  case stream
  when "trace"
    doc.delete("controlPushed")
    key = doc["requestId"] ? [doc["service"], doc["event"], doc["requestId"], doc["attemptId"], doc["upstreamResponseId"]] : [doc]
    [output(doc, identity(key), "audit", date)]
  when "inference"
    return sse_block(doc, date, now, today) if doc["event"] == "sse_block"
    doc["occurredMicros"] = at.epochSecond * 1_000_000 + at.nano / 1000
    return archive(doc, date) if doc["event"] == "archive_piece"
    raise ArgumentError unless @inference_kinds.include?(doc["event"])
    encoded = doc.key?("bodyEncoding")
    raw = inference_body(doc)
    doc["storedBytes"] = raw.bytesize + (doc["output"] ? Base64.strict_decode64(doc["output"]).bytesize : 0)
    %w[utf8 logText prefixBytes bodyTail scanBody frames sseBlock standalone deltaValuesIndexed].each { |field| doc.delete(field) }
    store_text(doc, raw)
    # Valid text already has its ES representation. Only a binary fallback still needs raw Base64.
    doc["body"] = Base64.strict_encode64(raw) if encoded && doc.key?("body")
    doc["scanBody"] = true unless doc.fetch("bodyPhraseReady")
    doc["multipart"] = doc.fetch("piece") != 0 || !doc.fetch("complete")
    key = [doc.fetch("requestId"), doc.fetch("attemptId"), doc["event"], doc.fetch("eventIndex"), doc.fetch("piece")]
    [output(doc, identity(key), "inference", date)]
  else
    raise ArgumentError
  end
rescue ArgumentError, KeyError, java.time.DateTimeException, LogStash::Json::ParserError
  digest = Digest::SHA256.hexdigest(line.to_s)
  now = java.time.Instant.now
  [output({"event" => "invalid_collector_record", "service" => "collector", "timestamp" => now.to_s,
           "stream" => stream, "lineSha256" => digest}, digest, "audit", now.atZone(@zone).toLocalDate)]
end

# The JSONL encoding is removed before ES indexing, including the binary fallback for invalid UTF-8.
def inference_body(doc)
  raw = Base64.strict_decode64(doc.fetch("body"))
  return raw unless doc.key?("bodyEncoding")
  raise ArgumentError, "Unknown inference body encoding" unless doc.delete("bodyEncoding") == "gzip"
  stream = java.util.zip.GZIPInputStream.new(java.io.ByteArrayInputStream.new(raw.to_java_bytes))
  decoded = stream.readNBytes(192 * 1024 + 1)
  raise ArgumentError, "Inference body exceeds 192 KiB" if decoded.length > 192 * 1024
  String.from_java_bytes(decoded).b
rescue java.io.IOException
  raise ArgumentError, "Invalid gzip inference body"
ensure
  stream.close if stream
end

def store_text(doc, raw)
  carry = doc.delete("searchPrefix")
  return store_delta(doc, raw) if doc["event"] == "send_to_provider_delta"
  prefix = "".b
  if @keyword && !carry.nil?
    raise ArgumentError unless doc.fetch("piece") > 0 && carry.is_a?(String) && carry.bytesize <= (@prefix_bytes + 2) / 3 * 4
    prefix = Base64.strict_decode64(carry)
    raise ArgumentError if prefix.bytesize > @prefix_bytes
  end
  joined = prefix.empty? ? raw : prefix + raw
  stop = @keyword ? utf8_end(joined) : joined.bytesize
  text = (stop == joined.bytesize ? joined : joined.byteslice(0, stop)).force_encoding("UTF-8")
  if text.valid_encoding?
    doc.delete("body")
    doc[@keyword ? "logText" : "utf8"] = text
    doc["prefixBytes"] = prefix.bytesize unless prefix.empty?
    doc["bodyTail"] = Base64.strict_encode64(joined.byteslice(stop..-1)) if stop < joined.bytesize
  elsif @keyword
    doc["logText"] = text.scrub
  end
  doc["bodyPhraseReady"] = @keyword && (doc.fetch("piece", 0).zero? || !carry.nil?)
end

def store_delta(doc, raw)
  text = raw.force_encoding("UTF-8")
  doc["bodyPhraseReady"] = false
  return unless text.valid_encoding?
  doc.delete("body")
  doc["utf8"] = text
  return unless @keyword && doc.fetch("piece").zero? && doc.fetch("complete")
  values = delta_values(text)
  return unless values
  doc["logText"] = values
  doc["bodyPhraseReady"] = doc["deltaValuesIndexed"] = true
rescue Java::ComFasterxmlJacksonCore::JsonProcessingException
  # A legacy partial or malformed envelope remains available as its original bytes.
end

def delta_values(text)
  parser = @delta_json.createParser(text)
  parser.nextToken
  headers, patch, template = {}, {}, {}
  has_patch = has_template = false
  delta_fields(parser) do |key|
    case key
    when "outboundModel", "inboundProtocol", "outboundProtocol"
      headers[key] = parser.getText.to_s if parser.currentToken.name == "VALUE_STRING"
    when "set"
      has_patch = parser.isExpectedStartObjectToken
      add_delta_literals(parser, patch) if has_patch
    when "arrays"
      delta_fields(parser) { delta_fields(parser) { |edit| add_delta_literals(parser, patch) if edit == "items" } }
    when "template"
      has_template = true
      add_delta_literals(parser, template)
    end
  end
  return if parser.nextToken || !headers["outboundModel"]
  return (headers.values_at("outboundModel", "inboundProtocol", "outboundProtocol").compact + template.keys).uniq if has_template
  ([headers.fetch("outboundModel")] + patch.keys).uniq if has_patch
ensure
  parser.close if parser
end

def delta_fields(parser)
  return unless parser.isExpectedStartObjectToken
  while (name = parser.nextFieldName)
    parser.nextToken
    yield name.to_s
    parser.skipChildren
  end
end

def add_delta_literals(parser, values)
  depth = 0
  loop do
    token = parser.currentToken
    depth += 1 if token.isStructStart
    depth -= 1 if token.isStructEnd
    # getText returns the wire spelling of a number, including trailing zeroes and exponent.
    values[parser.getText.to_s] = true if token.isScalarValue && token.name != "VALUE_NULL"
    break if depth.zero? || !parser.nextToken
  end
end

def utf8_end(bytes)
  length = bytes.bytesize
  (length - 1).downto([0, length - 3].max) do |i|
    lead = bytes.getbyte(i)
    next if lead.between?(128, 191)
    width = case lead
            when 194..223 then 2
            when 224..239 then 3
            when 240..244 then 4
            else 1
            end
    return i if length - i < width
    break
  end
  length
end

# A producer block is immutable. Push and pull use the same ID, even on replay at a retention boundary.
def sse_block(doc, date, now, today)
  raise ArgumentError if doc.key?("bodyEncoding")
  children = doc.fetch("frames")
  raise ArgumentError unless doc["service"] == "protocol" && children.is_a?(Array) && children.length.between?(1, 64)
  raise ArgumentError unless children.first.is_a?(Hash) && doc.fetch("timestamp") == children.first.fetch("timestamp")
  request = doc.fetch("requestId")
  attempt = doc.fetch("attemptId")
  raise ArgumentError unless request.is_a?(String) && attempt.is_a?(String)
  cutoff = now.minus(@duration)
  future = today.plusDays(3).atStartOfDay(@zone).toInstant
  size = 0
  previous = nil
  frames = []
  children.each do |child|
    raise ArgumentError unless child.is_a?(Hash) && !child.key?("bodyEncoding")
    index = child.fetch("eventIndex")
    raise ArgumentError unless index.is_a?(Integer) && index.between?(0, 0x7fff_ffff_ffff_ffff) && (previous.nil? || previous + 1 == index)
    previous = index
    raise ArgumentError unless child["timestamp"].is_a?(String) && child["body"].is_a?(String)
    raise ArgumentError if child.key?("output") && !child["output"].is_a?(String)
    at = java.time.Instant.parse(child.fetch("timestamp"))
    raise ArgumentError unless at.isBefore(future)
    raw = Base64.strict_decode64(child.fetch("body"))
    delta = child["output"]
    n = raw.bytesize + (delta ? Base64.strict_decode64(delta).bytesize : 0)
    size += n
    raise ArgumentError if size > 32 * 1024
    next if at.isBefore(cutoff)
    frame = {"i" => index, "t" => at.epochSecond * 1_000_000 + at.nano / 1000, "n" => n, "body" => child.fetch("body")}
    frame["output"] = delta if delta
    store_text(frame, raw)
    frame.delete("bodyPhraseReady")
    frames << frame
  end
  return [] if frames.empty?
  first, last = frames.map { |frame| frame["t"] }.minmax
  timestamp = java.time.Instant.ofEpochSecond(last.div(1_000_000), (last % 1_000_000) * 1000).to_s
  block = {"event" => "sse_chunk", "service" => "protocol", "requestId" => request, "attemptId" => attempt,
           "startedAt" => doc["timestamp"], "timestamp" => timestamp, "occurredMicros" => first, "lastMicros" => last,
           "sseBlock" => true, "piece" => 0, "complete" => true, "frameCount" => frames.length,
           "eventIndex" => frames.map { |frame| frame["i"] }, "frames" => frames}
  block["scanBody"] = true if frames.any? { |frame| !frame.key?("logText") }
  block["bodyPhraseReady"] = @keyword
  id = identity(["source-sse", request, attempt, children.first["eventIndex"], previous])
  [output(block, id, "inference", date)]
end

def archive(doc, date)
  raise ArgumentError if doc.key?("bodyEncoding")
  raw = Base64.strict_decode64(doc.fetch("body"))
  id = doc.fetch("archiveId")
  realtime_error = doc["service"] == "protocol" && doc["api"] == "dashscope-realtime" &&
    %w[realtime_error_input realtime_error_output].include?(doc["kind"])
  raise ArgumentError unless (doc["service"] == "gateway" || realtime_error) && raw.bytesize <= 192 * 1024
  doc["capturedAt"] = doc["timestamp"]
  doc["storedBytes"] = raw.bytesize
  doc["bodySha256"] = Digest::SHA256.hexdigest(raw)
  manifest = doc.select { |k, _| @archive_heads.include?(k) }
  manifest["event"] = "archive_manifest"
  [output(manifest, identity(["manifest", id]), "archive", date),
   output(doc, identity(["archive", id, doc.fetch("piece")]), "archive", date)]
end
