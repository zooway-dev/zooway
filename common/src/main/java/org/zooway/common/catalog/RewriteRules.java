package org.zooway.common.catalog;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** A missing group inherits. A present empty list turns the group off, including on the private catalog wire. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RewriteRules(Map<String, List<Body>> body, List<Header> requestHeaders, List<Header> responseHeaders) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Body(String op, String path, JsonNode value, String template, String generator) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Header(String name, String from, String value, String template, String generator) {}
}
