package org.zooway.common.catalog;

import java.net.URI;
import java.util.Locale;

/** Public-cloud binding carried by the catalog. An empty identity selects a resource API key. */
public record AzureBinding(String version, String identity) {
    public static final String CLASSIC = "2024-10-21";
    public static final String V1 = "v1";
    public static final String MODE = "azure";

    public boolean valid() {
        return (CLASSIC.equals(version) || V1.equals(version)) && identity != null
                && (identity.isEmpty() || validName(identity));
    }

    public boolean supports(String api) {
        return "openai-chat".equals(api) || (V1.equals(version) && "openai-responses".equals(api));
    }

    public static boolean validName(String value) {
        if (value == null || value.isEmpty() || value.length() > 64) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!alphanumeric(c) && (i == 0 || i == value.length() - 1 || (c != '-' && c != '_' && c != '.'))) return false;
        }
        return true;
    }

    private static boolean alphanumeric(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9';
    }

    public static boolean validHost(String host) {
        if (host == null) return false;
        int dot = host.indexOf('.');
        if (dot < 2 || dot > 63 || host.charAt(0) == '-' || host.charAt(dot - 1) == '-') return false;
        String suffix = host.substring(dot);
        if (!suffix.equals(".openai.azure.com") && !suffix.equals(".services.ai.azure.com")) return false;
        for (int i = 0; i < dot; i++) {
            char c = host.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-')) return false;
        }
        return true;
    }

    public static boolean validOrigin(URI uri) {
        return uri != null && "https".equals(uri.getScheme()) && validHost(uri.getHost())
                && uri.getHost().equals(uri.getRawAuthority()) && uri.getRawPath().isEmpty()
                && uri.getRawQuery() == null && uri.getRawFragment() == null;
    }

    /** Parse the untrusted pasted address once, before a provider/endpoint write. Endpoints own deployments. */
    public record Address(String origin, String version, String deployment) {
        public static Address parse(String address) {
            if (address == null || address.length() > 512) throw new IllegalArgumentException();
            var uri = URI.create(address);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null ||
                    !uri.getHost().equals(uri.getRawAuthority()) || uri.getRawFragment() != null)
                throw new IllegalArgumentException();
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!validHost(host)) throw new IllegalArgumentException();
            String origin = "https://" + host;
            String path = uri.getRawPath();
            if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            String query = uri.getRawQuery();
            if (path.isEmpty() && query == null) return new Address(origin, null, null);
            if (query == null && (path.equals("/openai/v1") || path.equals("/openai/v1/chat/completions")
                    || path.equals("/openai/v1/responses"))) return new Address(origin, V1, null);
            String prefix = "/openai/deployments/";
            String suffix = "/chat/completions";
            if (!path.startsWith(prefix) || !path.endsWith(suffix) || path.length() <= prefix.length() + suffix.length()
                    || query != null && !query.equals("api-version=" + CLASSIC)) throw new IllegalArgumentException();
            String deployment = path.substring(prefix.length(), path.length() - suffix.length());
            if (!validName(deployment)) throw new IllegalArgumentException();
            return new Address(origin, CLASSIC, deployment);
        }
    }
}
