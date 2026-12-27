package games.pixscape.studio.mcp;

import games.pixscape.studio.automation.StudioAutomation;
import games.pixscape.studio.service.asset.ImageImportSource;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.Assert.*;

/** Drives a real client while the GL thread controls each Studio turn. */
public final class PublicationProbe {
    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();

    public void check(Supplier<StudioAutomation> factory, ImageImportSource input, Runnable change) throws Exception {
        var access = new McpAccess(false, false, true);
        String secret = UUID.randomUUID().toString();
        access.replace("probe", secret);
        try (var server = StudioMcpServer.listen(0, tasks::add, factory, message -> {}, input, access)) {
            var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + server.port())
                    .endpoint("/mcp").addHttpRequestCustomizer((builder, method, uri, body, context) ->
                            builder.header("Authorization", "Bearer " + secret)).build();
            try (var client = McpClient.sync(transport).build()) {
                client.initialize();
                var scene = call(client, "get_scene", Map.of(), null);
                var rows = (List<?>) call(client, "inspect_game_object",
                        Map.of("view", "hierarchy", "sceneRef", scene.get("sceneRef")), null).get("rows");
                var root = (Map<?, ?>) rows.getFirst();
                var args = new HashMap<String, Object>();
                args.put("sceneRef", scene.get("sceneRef"));
                args.put("expectedRevision", scene.get("revision"));
                args.put("entityRef", root.get("entityRef"));
                args.put("name", "Witness");
                var preview = call(client, "publish_game_object", args, null);
                assertNotNull(preview.toString(), preview.get("previewRef"));
                args.put("previewOnly", false);
                args.put("previewRef", preview.get("previewRef"));
                var result = call(client, "publish_game_object", args, change);
                assertEquals(result.toString(), "IMPACT_MISMATCH", result.get("code"));
            }
        }
    }

    private Map<?, ?> call(McpSyncClient client, String tool, Map<String, Object> args, Runnable change)
            throws Exception {
        Runnable done = () -> {};
        var future = CompletableFuture.supplyAsync(() -> client.callTool(new CallToolRequest(tool, args, null)));
        future.whenComplete((response, failure) -> tasks.add(done));
        int turn = 0;
        while (true) {
            var task = tasks.poll(10, TimeUnit.SECONDS);
            assertNotNull(tool, task);
            if (task == done) {
                break;
            }
            if (++turn == 4 && change != null) {
                change.run();
            }
            task.run();
        }
        if (change != null) {
            assertEquals(4, turn);
        }
        return (Map<?, ?>) future.get().structuredContent();
    }
}
