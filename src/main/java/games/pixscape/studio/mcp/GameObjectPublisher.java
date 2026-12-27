package games.pixscape.studio.mcp;

import games.pixscape.studio.service.asset.GameObjectPublication;
import games.pixscape.studio.service.gameobject.GameObjectCatalog;
import games.pixscape.studio.service.gameobject.GameObjectInspection;

import java.util.LinkedHashMap;
import java.util.Map;

/** Public projection and bounded proof accounting. No session or editor references. */
final class GameObjectPublisher {
    private GameObjectPublisher() {}

    static Map<String, Object> impact(String scene, String entity, long revision, boolean publish,
                                      GameObjectCatalog.Encoded encoded, GameObjectPublication.Proof proof) {
        var model = encoded.model();
        var result = new LinkedHashMap<String, Object>();
        result.put("sceneRef", scene);
        result.put("entityRef", entity);
        result.put("name", proof.name());
        result.put("revision", revision);
        result.put("persistent", true);
        result.put("thumbnail", "DEFERRED");
        result.put("normalized", "Root X, Y and Z are reset to zero. Pivot and local poses are preserved.");
        result.put("entities", model.items().size());
        result.put("members", model.items().size() - 1);
        result.put("depth", model.items().stream().mapToInt(item -> item.depth()).max().orElse(0));
        result.put("shapes", model.items().stream().mapToInt(item -> item.shapes().size()).sum());
        result.put("joints", model.joints().size());
        result.put("resources", proof.resources().sources().size());
        result.put("resourceFiles", proof.files().size());
        result.put("published", publish);
        result.put("previewOnly", !publish);
        budget(scene, entity, encoded, proof);
        return result;
    }

    static void limit(long units) {
        if (units > 65_536) {
            throw new GameObjectInspection.Limit();
        }
    }

    /** Charge variable data and keys, not writer whitespace. Include both public references and proof strings. */
    private static void budget(String scene, String entity, GameObjectCatalog.Encoded encoded,
                               GameObjectPublication.Proof proof) {
        long units = 256L + proof.project().toString().length() + 2L * (scene.length() + entity.length()
                + proof.name().length()) + proof.digest().length() + proof.resources().tag().length();
        for (var dependency : proof.resources().sources()) {
            units += dependency.label().length() + dependency.path().length() + dependency.animation().length() + 2L;
        }
        for (var file : proof.files().entrySet()) {
            units += file.getKey().length() + file.getValue().hash().length() + 1L;
        }
        var tree = new com.badlogic.gdx.utils.JsonReader().parse(
                new String(encoded.bytes(), java.nio.charset.StandardCharsets.UTF_8));
        limit(units + units(tree));
    }

    private static long units(com.badlogic.gdx.utils.JsonValue node) {
        long count = node.isString() ? node.asString().length() : 1;
        if (node.name != null) {
            count += node.name.length();
        }
        for (var child = node.child; child != null; child = child.next) {
            count += units(child);
        }
        return count;
    }
}
