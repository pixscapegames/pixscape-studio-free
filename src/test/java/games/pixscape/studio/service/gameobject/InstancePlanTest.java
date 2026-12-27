package games.pixscape.studio.service.gameobject;

import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class InstancePlanTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void exactImpactLimitsRejectOneExtraItemInEveryDomain() {
        InstancePlan.checkLimits(100, 100, 100, 100);
        assertThrows(GameObjectInspection.Limit.class, () -> InstancePlan.checkLimits(101, 100, 100, 100));
        assertThrows(GameObjectInspection.Limit.class, () -> InstancePlan.checkLimits(100, 101, 100, 100));
        assertThrows(GameObjectInspection.Limit.class, () -> InstancePlan.checkLimits(100, 100, 101, 100));
        assertThrows(GameObjectInspection.Limit.class, () -> InstancePlan.checkLimits(100, 100, 100, 101));
    }

    @Test
    public void fullModelAndInspectionUseTheSameVerifiedContent() throws Exception {
        var root = folder.getRoot().toPath();
        var file = Files.createDirectories(root.resolve("gameobjects")).resolve("car.gameobject");
        var source = GameObjectAssetServiceTest.physicalHierarchyAsset();
        String json = new GameObjectAssetLoader().toJson(source);
        Files.writeString(file, json);
        var catalog = new GameObjectCatalog(root);
        var entry = catalog.scan().getFirst();
        var loaded = catalog.load(entry);
        assertEquals(catalog.detail(entry), loaded.model());
        assertEquals(2, loaded.asset().entities.size);
        assertEquals(1, loaded.asset().entities.first().physicsShapes.size);
        var time = Files.getLastModifiedTime(file);
        Files.writeString(file, json.replaceFirst("[a-z]", "Z"));
        Files.setLastModifiedTime(file, time);
        assertThrows(IOException.class, () -> catalog.verify(entry));
        assertThrows(IOException.class, () -> catalog.load(entry));
    }

    @Test
    public void invalidationDuringWorkRevokesTicketEvenWhenReattachedToSamePath() {
        var index = new GameObjectIndex();
        long first = index.bind("project");
        assertTrue(index.current("project", first));
        index.invalidate();
        assertFalse(index.current("project", first));
        long next = index.bind("project");
        index.release();
        index.bind("project");
        assertFalse(index.current("project", next));
        index.close();
        assertFalse(index.current("project", index.bind("project")));
    }

    @Test
    public void onlyNativeShaderFloatMapsCanCarryTheWriterTag() {
        var source = GameObjectAssetServiceTest.physicalHierarchyAsset();
        var params = new games.pixscape.runtime.gameobject.GameObjectAsset.ShaderParamsData();
        params.floats.put("u_radius", 1f);
        source.entities.get(0).shaderParams = params;
        String valid = new GameObjectAssetLoader().toJson(source);
        var charset = java.nio.charset.StandardCharsets.UTF_8;
        var restored = GameObjectModel.load(valid.getBytes(charset));
        org.junit.Assert.assertEquals(params.floats, restored.asset().entities.get(0).shaderParams.floats);
        assertThrows(IllegalArgumentException.class, () -> GameObjectModel.load(
                valid.replace("java.util.LinkedHashMap", "java.util.HashMap").getBytes(charset)));
        assertThrows(IllegalArgumentException.class, () -> GameObjectModel.load(
                valid.replace("floats", "other").getBytes(charset)));
    }

    @Test
    public void onlyNativeAnimatedClipRectanglesMayCarryTheirFinalClassTag() {
        var source = GameObjectAssetServiceTest.physicalHierarchyAsset();
        var data = new games.pixscape.runtime.gameobject.GameObjectAsset.SpatialRepresentationData();
        data.rectangles = new games.pixscape.runtime.spatial.ActorSpatialRectangles();
        data.rectangles.put(11, "idle", new games.pixscape.runtime.spatial.ActorSpatialRectangleData());
        data.rectangles.bindInitial(11, "idle");
        source.entities.first().spatialRepresentation = data;
        var valid = new GameObjectAssetLoader().toJson(source);
        var type = games.pixscape.runtime.spatial.ActorSpatialRectangleData.class.getName();
        assertTrue(valid.contains(type));
        var charset = java.nio.charset.StandardCharsets.UTF_8;
        var restored = GameObjectModel.load(valid.getBytes(charset));
        assertNotNull(restored.asset().entities.first().spatialRepresentation.rectangles.get(11, "idle"));
        for (String invalid : java.util.List.of(valid.replace(type, "java.lang.Object"),
                valid.replace("\"clips\"", "\"wrong\""), valid.replace("\"pivotX\"", "\"other\""))) {
            assertThrows(IllegalArgumentException.class, () -> GameObjectModel.load(invalid.getBytes(charset)));
        }
    }

    @Test
    public void polymorphicTagsCannotReachTheFullModelLoader() {
        var source = GameObjectAssetServiceTest.physicalHierarchyAsset();
        String valid = new GameObjectAssetLoader().toJson(source);
        String altered = "{\"class\":\"java.lang.Object\"," + valid.substring(1);
        assertThrows(IllegalArgumentException.class,
                () -> GameObjectModel.load(altered.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
