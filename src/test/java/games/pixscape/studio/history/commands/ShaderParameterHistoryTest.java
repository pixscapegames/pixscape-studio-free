package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.component.ShaderFloatParam;
import games.pixscape.runtime.component.ShaderParamsComponent;
import games.pixscape.studio.history.HistoryManager;
import org.junit.Assert;
import org.junit.Test;

public class ShaderParameterHistoryTest {
    @Test
    public void shaderUndoTargetsRestoredIdentityAndLeavesRecycledSlotAlone() {
        var world = new World(new WorldConfiguration());
        try {
            var history = new HistoryManager(16);
            var ids = history.historyIds();
            var materials = world.getMapper(RenderMaterialComponent.class);
            var params = world.getMapper(ShaderParamsComponent.class);
            int original = world.create();
            materials.create(original).shaderIdx = 1;
            var floats = params.create(original).floats;
            floats.add(new ShaderFloatParam("u_first", .75f));
            floats.add(new ShaderFloatParam("u_second", .25f));
            world.process();
            history.execute(new ChangeShaderCommand(world, ids, original, 2));
            long identity = ids.historyIdOfEntity(original);
            Assert.assertFalse(params.has(original));
            ids.unbindEntity(original);
            world.delete(original);
            world.process();
            int recycled = world.create();
            Assert.assertEquals(original, recycled);
            materials.create(recycled).shaderIdx = 9;
            ids.ensureForEntity(recycled);
            int restored = world.create();
            materials.create(restored).shaderIdx = 2;
            ids.bind(restored, identity);
            world.process();
            for (int i = 0; i < 3; i++) {
                history.undo();
                Assert.assertEquals(1, materials.get(restored).shaderIdx);
                var values = params.get(restored).floats;
                Assert.assertEquals(2, values.size);
                Assert.assertEquals("u_first", values.first().name);
                Assert.assertEquals(.75f, values.first().value, 0f);
                Assert.assertEquals("u_second", values.peek().name);
                Assert.assertEquals(.25f, values.peek().value, 0f);
                Assert.assertFalse(params.has(recycled));
                history.redo();
                Assert.assertFalse(params.has(restored));
                Assert.assertEquals(2, materials.get(restored).shaderIdx);
                Assert.assertEquals(9, materials.get(recycled).shaderIdx);
            }
        } finally {
            world.dispose();
        }
    }

    @Test
    public void shaderUndoDistinguishesAbsenceFromAnEmptyParameterComponent() {
        var world = new World(new WorldConfiguration());
        try {
            var history = new HistoryManager(8);
            int entity = world.create();
            world.getMapper(RenderMaterialComponent.class).create(entity).shaderIdx = 1;
            var params = world.getMapper(ShaderParamsComponent.class);
            history.execute(new ChangeShaderCommand(world, history.historyIds(), entity, 2));
            history.undo();
            Assert.assertFalse(params.has(entity));
            params.create(entity);
            history.execute(new ChangeShaderCommand(world, history.historyIds(), entity, 2));
            Assert.assertFalse(params.has(entity));
            history.undo();
            Assert.assertTrue(params.has(entity));
            Assert.assertEquals(0, params.get(entity).floats.size);
        } finally {
            world.dispose();
        }
    }

    @Test
    public void entityEditAndShaderSwitchUndoRestoreNamedValues() {
        World world = new World(new WorldConfiguration());
        int entity = world.create();
        RenderMaterialComponent material = world.getMapper(RenderMaterialComponent.class).create(entity);
        material.shaderIdx = 1;
        HistoryManager history = new HistoryManager(8);
        Array<ShaderFloatParam> override = new Array<>();
        override.add(new ShaderFloatParam("u_gain", 0.75f));

        history.execute(new ChangeShaderParametersCommand(world, entity, override));
        Assert.assertEquals(0.75f,
                world.getMapper(ShaderParamsComponent.class).get(entity).floats.first().value, 0f);
        history.execute(new ChangeShaderCommand(world, history.historyIds(), entity, 1));
        Assert.assertEquals(1, history.getCursor());
        Assert.assertEquals(0.75f, world.getMapper(ShaderParamsComponent.class).get(entity).floats.first().value, 0f);
        history.execute(new ChangeShaderCommand(world, history.historyIds(), entity, 2));
        Assert.assertFalse(world.getMapper(ShaderParamsComponent.class).has(entity));

        history.undo();
        Assert.assertEquals(1, material.shaderIdx);
        Assert.assertEquals("u_gain",
                world.getMapper(ShaderParamsComponent.class).get(entity).floats.first().name);
        history.undo();
        Assert.assertFalse(world.getMapper(ShaderParamsComponent.class).has(entity));
        history.redo();
        Assert.assertEquals(0.75f,
                world.getMapper(ShaderParamsComponent.class).get(entity).floats.first().value, 0f);
        world.dispose();
    }
}
