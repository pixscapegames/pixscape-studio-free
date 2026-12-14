package games.pixscape.studio.system;

import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.*;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.BufferUtils;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.component.SurfaceLightingComponent.Surface;
import games.pixscape.runtime.component.TextureRegionComponent;
import games.pixscape.runtime.render.DynamicEntityRenderState;
import games.pixscape.runtime.render.TiledRenderState;
import games.pixscape.runtime.system.LightingGeometrySystem;
import games.pixscape.runtime.render.FrameRenderQueue;
import games.pixscape.runtime.render.LayerStateSOA;
import games.pixscape.runtime.render.ShaderMode;
import games.pixscape.runtime.render.batch.GLCaps;
import games.pixscape.runtime.render.batch.performance.RenderStats;
import games.pixscape.runtime.render.batch.performance.RenderStatsSink;
import games.pixscape.runtime.render.lighting.*;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.runtime.service.NormalMapBinding;
import games.pixscape.runtime.service.ShaderRegistry;
import games.pixscape.runtime.service.TextureRegistry;
import games.pixscape.studio.batch.TextureArrayMeshBatchStudio;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.EditLightingCommand;
import games.pixscape.studio.history.commands.EditLightingSurfaceCommand;
import games.pixscape.studio.model.EntityKind;
import org.junit.Assert;

/**
 * Pixel oracle for the actual Studio submit system, including cold selection with previews.
 */
final class StudioForwardFallbackGlCheck {
    static void run() throws Exception {
        ShaderRegistry.initDefaults();
        Texture back = texture(.1f, .2f, .7f, 1), front = texture(.7f, .1f, .2f, .35f);
        Texture first = texture(.1f, .8f, .2f, .6f), second = texture(.8f, .6f, .1f, .75f);
        Texture normal = texture(.8f, .5f, .9f, 1);
        AtlasRuntimeService.TextureArrayBundle old = AtlasRuntimeService.buildTextureArrayFromTextures(Array.with(back, front), 1, 1, GLCaps.detect());
        AtlasRuntimeService.TextureArrayBundle packed = AtlasRuntimeService.buildTextureArrayFromTextures(Array.with(back, front, first, second), 1, 1, GLCaps.detect());
        try {
            shadowPublications();
            independentPasses(old, packed, back, first, front);
            for (boolean normals : new boolean[]{true, false})
                for (boolean forward : new boolean[]{true, false}) {
                    try (Fixture f = new Fixture(old, first, forward, normals)) {
                        var ctor = NormalMapBinding.class.getDeclaredConstructor(TextureAtlas.AtlasRegion.class, TextureAtlas.AtlasRegion.class);
                        ctor.setAccessible(true);
                        NormalMapBinding binding = ctor.newInstance(new TextureAtlas.AtlasRegion(first, 0, 0, 1, 1), new TextureAtlas.AtlasRegion(normal, 0, 0, 1, 1));
                        LightingSurface surface = surface();
                        surface.normalMap = binding;
                        f.q.lighting.entities.put(f.entity, surface);
                        f.q.lighting.tiles.put(0, surface);
                        LightingFrame.Light light = new LightingFrame.Light();
                        light.x = 0;
                        light.y = 0;
                        light.z = 128;
                        light.radius = 512;
                        light.falloff = 1;
                        light.intensity = .7f;
                        light.r = 1;
                        light.g = .5f;
                        light.b = .3f;
                        light.resolution = 256;
                        f.q.lighting.lights.add(light);
                        for (byte domain : new byte[]{FrameRenderQueue.SOURCE_ECS, FrameRenderQueue.SOURCE_TILED, FrameRenderQueue.SOURCE_VFX}) {
                            int[] modes = domain == FrameRenderQueue.SOURCE_VFX ? new int[]{0, 1, 2, 3, 4, 7} : new int[]{0, 1, 2, 7};
                            for (int mode : modes)
                                for (boolean exempt : new boolean[]{false, true}) {
                                    fill(f, back, first, front, domain, mode, exempt);
                                    Assert.assertThrows(LightingAdmissionException.class, () -> ForwardAdmission.validateQueue(f.q, old, normals));
                                    byte[] before = f.render(old);
                                    Assert.assertEquals("The queue is never filtered or rewritten", 3, f.q.size);
                                    if (forward)
                                        Assert.assertTrue("Fallback must already draw", f.stats.drawnQuads >= 3);
                                    if (forward) Assert.assertEquals(1, f.submit.forwardRenderer().presentationDraws);
                                    byte[] after = f.render(packed);
                                    equal("packed/preview/packed domain=" + domain + " blend=" + mode + " normals=" + normals + " forward=" + forward, before, after);
                                    if (forward) {
                                        long draws = f.stats.drawCalls, uploads = f.stats.bufferUploads;
                                        f.render(packed);
                                        Assert.assertEquals("Stable all-packed draws", draws, f.stats.drawCalls);
                                        Assert.assertEquals("Stable all-packed uploads", uploads, f.stats.bufferUploads);
                                    }
                                    // A second frame texture can appear while the original bundle is still active.
                                    fill(f, back, second, front, domain, mode, exempt);
                                    byte[] changed = f.render(old);
                                    equal("Second pending frame", changed, f.render(packed));
                                    if (mode == 1)
                                        Assert.assertFalse("Animation must visibly change before publication", java.util.Arrays.equals(before, changed));
                                }
                        }
                        // Shared shadow resources must survive packed/preview shader switches too.
                        fill(f, back, first, front, FrameRenderQueue.SOURCE_ECS, 1, false);
                        light.quality = 0;
                        byte[] unshadowed = f.render(old);
                        ShadowExclusionIdentities identities = new ShadowExclusionIdentities();
                        surface.shadowGroupId = identities.idForActor(f.entity);
                        float[] blocker = surface.vertices.clone();
                        for (int v = 0; v < blocker.length; v += 8) {
                            blocker[v] *= .5f;
                            blocker[v + 1] *= .5f;
                            blocker[v + 2] = 64;
                        }
                        LightingFrame.Caster caster = new LightingFrame.Caster();
                        caster.surface = new LightingSurface(blocker);
                        caster.surface.shadowGroupId = surface.shadowGroupId;
                        caster.texture = TextureRegistry.handleOf(first);
                        caster.u2 = caster.v2 = 1;
                        caster.bounds();
                        f.q.lighting.casters.add(caster);
                        for (int quality : new int[]{1, 2}) {
                            light.quality = quality;
                            caster.surface.shadowGroupId = surface.shadowGroupId;
                            equal("Own shadow excluded for a preview", unshadowed, f.render(old));
                            caster.surface.shadowGroupId = identities.idForActor(f.lightEntity);
                            byte[] occluded = f.render(old);
                            Assert.assertFalse("External caster must darken preview pixels", java.util.Arrays.equals(unshadowed, occluded));
                            long shadowDraws = f.stats.shadowDraws;
                            equal("Shared shadows across publication", occluded, f.render(packed));
                            Assert.assertEquals("Mixed routing does not replay the shadow pass", shadowDraws, f.stats.shadowDraws);
                        }
                        f.q.lighting.casters.clear();
                        light.quality = 0;
                        fill(f, back, first, front, FrameRenderQueue.SOURCE_ECS, 1, false);
                        f.render(old);
                        f.q.textureHandle[1] = 0;
                        if (forward) Assert.assertThrows(LightingAdmissionException.class, () -> f.render(old));
                        f.q.textureHandle[1] = TextureRegistry.handleOf(first);
                        f.render(old); // Rejection does not poison the next valid frame.
                        checkSurfaceEdits(f, old, packed, binding);
                        // Cold toggling must also admit live previews (not only already admitted worlds).
                        f.meta.forwardLighting = false;
                        f.submit.prepareComposition();
                        f.meta.forwardLighting = true;
                        f.submit.prepareComposition();
                        f.render(old);
                    }
                }
        } finally {
            old.textureArray.dispose();
            packed.textureArray.dispose();
            for (Texture t : new Texture[]{back, front, first, second, normal}) {
                t.getTextureData().consumePixmap().dispose();
                TextureRegistry.release(t);
                t.dispose();
            }
            ShaderRegistry.disposeAll();
        }
    }


    private static void independentPasses(AtlasRuntimeService.TextureArrayBundle old,
                                          AtlasRuntimeService.TextureArrayBundle packed,
                                          Texture back, Texture preview, Texture front) {
        try (Fixture f = new Fixture(old, preview, false, false)) {
            f.q.lighting.entities.put(f.entity, surface());
            f.q.lighting.lights.add(shadowLight(0));
            f.q.lighting.casters.add(blocker(back, 0, 32, 1));
            fill(f, back, preview, front, FrameRenderQueue.SOURCE_ECS, 1, false);
            // The standalone receiver precedes the first exemption. E only samples the packed front.
            f.q.ignoreAmbientLighting[2] = true;
            byte[] expected = strategies(f, packed, true, true, false);
            equal("Standalone receiver only", expected, strategies(f, old, false, true, false));
            Assert.assertEquals(1, f.submit.lightingRenderer().arrayShadowLights);
            equal("No published array", expected, strategies(f, null, false, false, true));
            // An additive preview is excluded from receivers but remains between two packed E entries.
            f.q.blend[1] = 4;
            f.q.ignoreAmbientLighting[0] = f.q.ignoreAmbientLighting[1] = true;
            byte[] mixed = strategies(f, old, true, true, true);
            equal("Ordered E segments", mixed, strategies(f, packed, true, true, false));
            f.q.layerIndex[1] = 42;
            strategies(f, old, true, true, false);
            f.q.layerIndex[1] = 0;
            f.batch.setTextureArrayBundle(packed);
            f.submit.beginFrameSubmission();
            try {
                Assert.assertThrows(LightingAdmissionException.class, () -> f.world.process());
            } finally {
                f.submit.endFrameSubmission();
            }
            equal("Reprepared publication", mixed, strategies(f, packed, true, true, false));

            // Keep a packed material replay between two previews. Only the middle entry has an atlas shader.
            f.q.clear();
            add(f, preview, FrameRenderQueue.SOURCE_VFX, 1, 0, 40, 0);
            add(f, back, FrameRenderQueue.SOURCE_ECS, 1, 8, 56, f.entity);
            add(f, preview, FrameRenderQueue.SOURCE_VFX, 1, 24, 64, 0);
            f.q.shader[1] = ShaderRegistry.indexOf("glow_pulse");
            Assert.assertTrue(ShaderRegistry.isUnlit(f.q.shader[1]));
            f.q.ignoreAmbientLighting[0] = true;
            byte[] exemptPreview = f.render(old);
            equal("Packed Unlit replay between previews", f.render(packed), exemptPreview);
            // Isolate E from the receiver mask, which depends on the authored shader.
            f.q.lighting.lights.clear();
            byte[] explicit = f.render(old);
            f.q.ignoreAmbientLighting[0] = false;
            Assert.assertFalse(java.util.Arrays.equals(explicit, f.render(old)));
            f.q.shader[0] = f.q.shader[1];
            Assert.assertTrue(games.pixscape.runtime.render.AmbientContributionRenderer.ignoresAmbient(f.q, 0));
            equal("Standalone Unlit keeps the ambient exemption", explicit, f.render(old));
        }
    }

    private static byte[] strategies(Fixture f, AtlasRuntimeService.TextureArrayBundle bundle,
                                     boolean arrayReceiver, boolean arrayAmbient, boolean classicAmbient) {
        GL30 gl = Gdx.gl30;
        boolean[] draws = new boolean[4];
        Gdx.gl = Gdx.gl20 = Gdx.gl30 = (GL30) java.lang.reflect.Proxy.newProxyInstance(GL30.class.getClassLoader(),
                new Class[]{GL30.class}, (proxy, method, args) -> {
                    if (method.getName().equals("glDrawArrays") || method.getName().equals("glDrawElements")) {
                        var id = BufferUtils.newIntBuffer(1);
                        gl.glGetIntegerv(GL20.GL_CURRENT_PROGRAM, id);
                        if (gl.glGetUniformLocation(id.get(0), "u_quality") >= 0) {
                            draws[gl.glGetUniformLocation(id.get(0), "u_colorArray") >= 0 ? 0 : 1] = true;
                        } else if (gl.glGetUniformLocation(id.get(0), "u_ambientArray") >= 0) {
                            draws[2] = true;
                        } else if (gl.glGetUniformLocation(id.get(0), "u_tex3") >= 0
                                && gl.glGetAttribLocation(id.get(0), "a_flags") >= 0
                                && gl.glGetUniformLocation(id.get(0), "u_entityParams") < 0) {
                            draws[3] = true;
                        }
                    }
                    return method.invoke(gl, args);
                });
        try {
            byte[] pixels = f.render(bundle);
            Assert.assertArrayEquals(new boolean[]{arrayReceiver, !arrayReceiver, arrayAmbient, classicAmbient}, draws);
            return pixels;
        } finally {
            Gdx.gl = Gdx.gl20 = Gdx.gl30 = gl;
        }
    }

    /** Asymmetric previews and publications use the same UVs but opposite alpha silhouettes. */
    private static void shadowPublications() throws Exception {
        Texture original = silhouette(0), replacement = silhouette(8);
        var old = AtlasRuntimeService.buildTextureArrayFromTextures(Array.with(original), 16, 16, GLCaps.detect());
        var next = AtlasRuntimeService.buildTextureArrayFromTextures(Array.with(replacement, original), 16, 16, GLCaps.detect());
        try {
            for (boolean forward : new boolean[]{true, false}) {
                try (Fixture f = new Fixture(null, original, forward, false)) {
                    f.q.lighting.entities.put(f.entity, surface());
                    LightingFrame.Light light = shadowLight(0);
                    f.q.lighting.lights.add(light);
                    LightingFrame.Caster front = blocker(original, 0, 32, 1);
                    f.q.lighting.casters.add(front);
                    LightingFrame.Caster back = blocker(original, 0, 16, 99);
                    back.texture = TextureRegistry.WHITE_HANDLE;
                    f.q.lighting.casters.add(back);
                    add(f, original, FrameRenderQueue.SOURCE_ECS, 1, 8, 56, f.entity);
                    for (int quality : new int[]{1, 2}) {
                        light.quality = quality;
                        f.q.ignoreAmbientLighting[0] = !forward && quality == 2;
                        front.texture = f.q.textureHandle[0] = TextureRegistry.handleOf(original);
                        byte[] before = checkShadow(f, null, false, 32);
                        // A second preview is in range but outside the two center probes.
                        f.q.lighting.casters.add(blocker(replacement, 80, 32, 7));
                        checkShadow(f, null, false, 32);
                        checkShadow(f, old, false, 32);
                        f.q.lighting.casters.pop();
                        Assert.assertArrayEquals(before, checkShadow(f, old, true, 32));
                        front.texture = f.q.textureHandle[0] = TextureRegistry.handleOf(replacement);
                        byte[] pending = checkShadow(f, old, false, -32);
                        Assert.assertFalse(java.util.Arrays.equals(before, pending));
                        // Each half of the canvas must switch coverage with the sampled shadow identity.
                        for (int x : new int[]{16, 48}) {
                            int pixel = (16 * 64 + x) * 4;
                            Assert.assertNotEquals(before[pixel], pending[pixel]);
                        }
                        // Pending and rejected candidates keep the published snapshot and fresh preview.
                        Assert.assertArrayEquals(pending, checkShadow(f, old, false, -32));
                        Assert.assertArrayEquals(pending, checkShadow(f, next, true, -32));
                        Assert.assertArrayEquals(pending, checkShadow(f, null, false, -32));
                    }
                    front.texture = TextureRegistry.INVALID_HANDLE;
                    Assert.assertThrows(LightingAdmissionException.class, () -> f.submit.lightingRenderer().prepareFrame(f.q.lighting));
                    // A visible standalone receiver and an out-of-range caster cannot demote light A.
                    front.texture = TextureRegistry.handleOf(original);
                    f.q.lighting.casters.add(blocker(replacement, 630, 32, 7));
                    checkShadow(f, old, true, 32);
                    if (!forward) {
                        f.q.lighting.lights.add(shadowLight(200));
                        f.render(old);
                        Assert.assertEquals(1, f.submit.lightingRenderer().arrayShadowLights);
                        Assert.assertEquals(1, f.submit.lightingRenderer().classicShadowLights);
                        Assert.assertEquals(24, f.submit.lightingRenderer().shadowDraws);
                    }
                }
            }
        } finally {
            old.textureArray.dispose();
            next.textureArray.dispose();
            for (Texture image : new Texture[]{original, replacement}) {
                TextureRegistry.release(image);
                image.getTextureData().consumePixmap().dispose();
                image.dispose();
            }
        }
    }

    private static Texture silhouette(int x) {
        Pixmap pixels = new Pixmap(16, 16, Pixmap.Format.RGBA8888);
        pixels.setColor(Color.WHITE);
        pixels.fillRectangle(x, 0, 8, 16);
        Texture page = new Texture(pixels);
        page.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear);
        return page;
    }

    private static LightingFrame.Light shadowLight(float x) {
        LightingFrame.Light light = new LightingFrame.Light();
        light.x = x;
        light.z = 64;
        light.radius = 250;
        light.falloff = light.intensity = light.r = light.g = light.b = 1;
        light.resolution = 256;
        light.quality = 1;
        return light;
    }

    private static LightingFrame.Caster blocker(Texture page, float x, float z, int group) {
        LightingFrame.Caster caster = new LightingFrame.Caster();
        caster.texture = TextureRegistry.handleOf(page);
        caster.u2 = caster.v2 = 1;
        caster.surface = surface();
        caster.surface.shadowGroupId = group;
        float[] v = caster.surface.vertices;
        for (int i = 0; i < v.length; i += 8) {
            v[i] = x + 32 * v[i + 3] - 16;
            v[i + 1] = 32 * v[i + 4] - 16;
            v[i + 2] = z;
        }
        caster.bounds();
        return caster;
    }

    private static byte[] checkShadow(Fixture f, AtlasRuntimeService.TextureArrayBundle bundle,
                                      boolean array, int offset) throws Exception {
        byte[] image = f.render(bundle);
        LightingRenderer renderer = f.submit.lightingRenderer();
        Assert.assertEquals(array ? 1 : 0, renderer.arrayShadowLights);
        Assert.assertEquals(array ? 0 : 1, renderer.classicShadowLights);
        Assert.assertEquals(1, sample(renderer, "atlas", 1, offset), .001f);
        Assert.assertEquals(99, sample(renderer, "atlas", 1, -offset), .001f);
        Assert.assertEquals(.132f, sample(renderer, "atlas", 0, offset), .005f);
        Assert.assertEquals(.198f, sample(renderer, "secondAtlas", 0, offset), .005f);
        Assert.assertEquals(0, renderer.twoDepthShadowUploads);
        return image;
    }

    private static float sample(LightingRenderer renderer, String field, int attachment, int offset) throws Exception {
        var member = LightingRenderer.class.getDeclaredField(field);
        member.setAccessible(true);
        var target = (com.badlogic.gdx.graphics.glutils.FrameBuffer) member.get(renderer);
        var pixel = BufferUtils.newFloatBuffer(1);
        Gdx.gl.glBindFramebuffer(GL20.GL_FRAMEBUFFER, target.getFramebufferHandle());
        Gdx.gl30.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0 + attachment);
        Gdx.gl.glReadPixels(640 + offset, 384, 1, 1, GL30.GL_RED, GL20.GL_FLOAT, pixel);
        Gdx.gl30.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        Gdx.gl.glBindFramebuffer(GL20.GL_FRAMEBUFFER, 0);
        return pixel.get(0);
    }

    static void suppliedMaterials() {
        ShaderRegistry.initDefaults();
        Texture image = texture(.12f, .2f, .3f, 1);
        AtlasRuntimeService.TextureArrayBundle packed = AtlasRuntimeService.buildTextureArrayFromTextures(Array.with(image), 1, 1, GLCaps.detect());
        try {
            for (boolean normals : new boolean[]{false, true})
                for (boolean forward : new boolean[]{false, true})
                    for (String name : new String[]{"glow_pulse", "wave_uv", "outline_soft"})
                        try (Fixture f = new Fixture(packed, image, forward, normals)) {
                            int shader = ShaderRegistry.indexOf(name);
                            f.world.getMapper(RenderMaterialComponent.class).get(f.entity).shaderIdx = shader;
                            f.q.clear();
                            add(f, image, FrameRenderQueue.SOURCE_ECS, 1, 8, 56, f.entity);
                            f.q.shader[0] = shader;
                            LightingSurface surface = surface();
                            surface.materialShader = shader;
                            f.q.lighting.entities.put(f.entity, surface);
                            LightingFrame.Light light = new LightingFrame.Light();
                            light.x = 0;
                            light.y = 0;
                            light.z = 128;
                            light.radius = 512;
                            light.falloff = 1;
                            light.intensity = .3f;
                            light.r = 1;
                            light.g = .5f;
                            light.b = .3f;
                            light.resolution = 256;
                            f.q.lighting.lights.add(light);
                            LightingFrame authoredFrame = f.q.lighting;
                            f.submit.setLightingEnabled(false);
                            f.meta.lightingEnabled = false;
                            byte[] off = f.render(packed);
                            f.submit.setLightingEnabled(true);
                            f.meta.lightingEnabled = true;
                            f.q.lighting = authoredFrame;
                            byte[] lit = f.render(packed);
                            int center = (16 * 64 + 32) * 4;
                            Assert.assertTrue(name + " draws in Studio", (off[center] & 255) > 0);
                            if (name.equals("glow_pulse")) equal(name + " stays emissive", off, lit);
                            else
                                Assert.assertFalse(name + " receives Studio lighting", java.util.Arrays.equals(off, lit));
                            if (forward) Assert.assertEquals(1, f.submit.forwardRenderer().presentationDraws);
                        }
        } finally {
            packed.textureArray.dispose();
            image.getTextureData().consumePixmap().dispose();
            TextureRegistry.release(image);
            image.dispose();
            ShaderRegistry.disposeAll();
        }
    }

    /** Publish the authored quad on the next ECS tick, then compare both Studio texture paths. */
    private static void checkSurfaceEdits(Fixture f, AtlasRuntimeService.TextureArrayBundle preview,
                                          AtlasRuntimeService.TextureArrayBundle packed, NormalMapBinding normal) {
        var dynamic = new DynamicEntityRenderState(4);
        var queue = new FrameRenderQueue(4);
        var geometry = new LightingGeometrySystem(dynamic, new TiledRenderState(4), queue, new LayerStateSOA(1));
        var world = new World(new WorldConfigurationBuilder().with(geometry).build());
        try {
            int id = world.create();
            world.getMapper(EntityMetaComponent.class).create(id).kind = EntityKind.SPRITE;
            world.getMapper(RenderMaterialComponent.class).create(id);
            world.getMapper(TextureRegionComponent.class).create(id);
            int slot = dynamic.acquireSlotForEntity(id);
            dynamic.enabled[slot] = true;
            dynamic.x1[slot] = dynamic.x2[slot] = 8;
            dynamic.x3[slot] = dynamic.x4[slot] = 56;
            dynamic.y2[slot] = dynamic.y3[slot] = 32;
            var history = new HistoryManager(10);
            java.util.function.Supplier<byte[]> frame = () -> {
                world.process();
                var surface = queue.lighting.entities.get(id);
                surface.normalMap = normal;
                f.q.lighting.entities.put(f.entity, surface);
                byte[] pixels = f.render(preview);
                equal("Lighting edit before and after packing", pixels, f.render(packed));
                return pixels;
            };
            byte[] sprite = frame.get();
            history.execute(new EditLightingSurfaceCommand(world, history.historyIds(), id, Surface.GROUND));
            byte[] ground = frame.get();
            Assert.assertFalse("Switching to Ground must change lighting", java.util.Arrays.equals(sprite, ground));
            history.execute(new EditLightingCommand(world, history.historyIds(), id, EditLightingCommand.Property.ALTITUDE, -96.5f));
            byte[] raised = frame.get();
            Assert.assertFalse("Altitude must change lighting", java.util.Arrays.equals(ground, raised));
            history.undo();
            equal("Undo altitude", ground, frame.get());
            history.undo();
            equal("Remove the optional component", sprite, frame.get());
            history.redo();
            equal("Redo Ground", ground, frame.get());
            history.execute(new EditLightingSurfaceCommand(world, history.historyIds(), id, Surface.SPRITE));
            equal("Manual return to Sprite", sprite, frame.get());
        } finally {
            world.dispose();
        }
    }

    private static void fill(Fixture f, Texture back, Texture preview, Texture front, byte domain, int blend, boolean exempt) {
        f.q.clear();
        add(f, back, FrameRenderQueue.SOURCE_VFX, 0, 0, 64, 0);
        add(f, preview, domain, blend, 8, 56, f.entity);
        f.q.ignoreAmbientLighting[1] = exempt;
        add(f, front, FrameRenderQueue.SOURCE_VFX, 1, 24, 64, 0);
    }

    private static void add(Fixture f, Texture texture, byte domain, int blend, float left, float right, int entity) {
        f.q.addQuad(TextureRegistry.handleOf(texture), ShaderRegistry.indexOf(ShaderMode.TEXTURE_ARRAY.defaultShaderName()), blend,
                0, 0, 0, 0, left, 0, left, 32, right, 32, right, 0, 0, 0, 1, 1, Color.toFloatBits(.8f, .7f, .9f, .8f), (byte) 0, domain, 0, entity);
    }

    private static Texture texture(float r, float g, float b, float a) {
        Pixmap p = new Pixmap(1, 1, Pixmap.Format.RGBA8888);
        p.setColor(r, g, b, a);
        p.fill();
        return new Texture(p);
    }

    private static LightingSurface surface() {
        float[] v = new float[48];
        int[] corners = {0, 1, 2, 0, 2, 3};
        float[] x = {8, 8, 56, 56}, y = {0, 32, 32, 0};
        for (int i = 0; i < 6; i++) {
            int c = corners[i], o = i * 8;
            v[o] = LightingCoordinates.worldX(x[c], y[c], 0);
            v[o + 1] = LightingCoordinates.worldY(x[c], y[c], 0);
            v[o + 3] = c >= 2 ? 1 : 0;
            v[o + 4] = c == 1 || c == 2 ? 1 : 0;
            v[o + 7] = 1;
        }
        LightingSurface s = new LightingSurface(v);
        s.forwardTopology = ForwardTopology.NATIVE;
        s.twoSided = true;
        return s;
    }

    private static void equal(String label, byte[] a, byte[] b) {
        for (int i = 0; i < a.length; i++) Assert.assertEquals(label + " byte=" + i, a[i] & 255, b[i] & 255, 1);
    }

    private static final class Fixture implements AutoCloseable {
        final FrameRenderQueue q = new FrameRenderQueue(8);
        final TextureArrayMeshBatchStudio batch = new TextureArrayMeshBatchStudio(64);
        final RenderStats stats = new RenderStats();
        final SceneMeta meta = new SceneMeta();
        final StudioRenderSubmitSystem submit;
        final World world;
        final int entity;
        final int lightEntity;

        Fixture(AtlasRuntimeService.TextureArrayBundle bundle, Texture preview, boolean forward, boolean normals) {
            batch.setTextureArrayBundle(bundle);
            LayerStateSOA layers = new LayerStateSOA(1);
            layers.enabled[0] = true;
            layers.touchLayerIndex(0);
            OrthographicCamera cam = new OrthographicCamera(64, 32);
            cam.position.set(32, 16, 0);
            cam.update();
            meta.forwardLighting = forward;
            meta.useNormalMaps = normals;
            meta.ambientMulR = .2f;
            meta.ambientMulG = .3f;
            meta.ambientMulB = .4f;
            submit = new StudioRenderSubmitSystem(layers, q, cam, batch, stats, new RenderStatsSink(100)).setSceneSettings(meta);
            world = new World(new WorldConfigurationBuilder().with(submit).build());
            entity = world.create();
            var material = world.getMapper(RenderMaterialComponent.class).create(entity);
            material.textureHandle = TextureRegistry.handleOf(preview);
            material.shaderIdx = ShaderRegistry.indexOf(ShaderMode.TEXTURE_ARRAY.defaultShaderName());
            material.blendModeId = 1;
            lightEntity = world.create();
            var light = world.getMapper(games.pixscape.runtime.component.light.PointLightComponent.class).create(lightEntity);
            light.shadowQuality = 1;
            light.shadowResolution = 256;
            world.process();
        }

        byte[] render(AtlasRuntimeService.TextureArrayBundle bundle) {
            stats.reset();
            batch.setTextureArrayBundle(bundle);
            Gdx.gl.glViewport(0, 0, 64, 32);
            submit.prepareComposition();
            if (meta.lightingEnabled) submit.lightingRenderer().prepareFrame(q.lighting);
            Gdx.gl.glClearColor(.1f, .2f, .3f, .4f);
            Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);
            submit.beginFrameSubmission();
            try {
                world.process();
            } finally {
                submit.endFrameSubmission();
            }
            var pixels = BufferUtils.newByteBuffer(64 * 32 * 4);
            Gdx.gl.glReadPixels(0, 0, 64, 32, GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE, pixels);
            Assert.assertEquals(GL20.GL_NO_ERROR, Gdx.gl.glGetError());
            byte[] result = new byte[pixels.capacity()];
            pixels.get(result);
            return result;
        }

        public void close() {
            world.dispose();
            batch.close();
        }
    }
}
