package games.pixscape.studio.mcp;

import java.util.Map;

/** Stored separately from projects and from the protected credentials. */
record McpPreferences(McpOptions options, Map<String, ClientLink> links) {
    McpPreferences {
        java.util.Objects.requireNonNull(options);
        links = Map.copyOf(links);
        links.forEach((key, link) -> {
            if (!key.equals(link.client()) || link.active() && link.port() != options.port()) {
                throw new IllegalArgumentException("Invalid association");
            }
        });
    }
}
