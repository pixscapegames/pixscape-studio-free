package games.pixscape.studio.mcp;

import games.pixscape.studio.service.asset.ImageImportSource;

import java.util.function.Consumer;

/** Narrow lifecycle boundary. The settings editor does not depend on Studio's automation graph. */
interface McpEndpoint extends AutoCloseable {
    RenderCapture pendingCapture();
    void clientChanged();
    void releaseProject();
    void disarm();

    @Override
    void close();
}

@FunctionalInterface
interface EndpointFactory {
    McpEndpoint open(int port, ImageImportSource input, McpAccess rights, Consumer<String> log);
}
