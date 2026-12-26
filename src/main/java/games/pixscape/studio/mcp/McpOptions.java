package games.pixscape.studio.mcp;

/** Global Studio settings, never stored in a project. Read is implicit when enabled. */
public record McpOptions(boolean enabled, boolean autoStart, int port, boolean view, boolean edit,
                         boolean assets, String directory) {
    public static final McpOptions DEFAULT = new McpOptions(false, false, 37651, false, false, false, "");

    public McpOptions {
        if (port < 1024 || port > 65535 || directory == null || assets && directory.isBlank()) {
            throw new IllegalArgumentException("Invalid MCP preferences");
        }
        autoStart &= enabled;
    }

    public String url() {
        return "http://127.0.0.1:" + port + "/mcp";
    }
}
