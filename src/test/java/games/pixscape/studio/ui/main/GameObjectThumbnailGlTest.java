package games.pixscape.studio.ui.main;

import com.artemis.Aspect;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.graphics.glutils.FrameBuffer;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.Group;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.BufferUtils;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.gameobject.GameObjectPreviewCapture;
import games.pixscape.studio.ui.asset.AssetNode;
import games.pixscape.studio.ui.asset.AssetsThumbsView;
import games.pixscape.studio.ui.asset.FolderTreeView;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/** Real desktop GL tests. The production queue writes the PNGs inspected here. */
public class GameObjectThumbnailGlTest {
    @Test
    public void savedPixelsRespectHierarchyColorAlphaOrientationAndExcludeParticles() throws Exception {
        withStudio(700, (studio, root) -> {
            FileHandle file = project(studio, root.child("pixels"));
            int white = addImage(file.parent(), "white", 8, 8);
            writeWhite(file.parent().child("orig/images/white.png"));
            var database = AssetMetaDatabase.load(file.parent().child("assets.json"));
            int particle = database.registerIfAbsent(AssetType.PARTICLE, "particles/fire", "orig/effects/missing.p",
                    AssetMeta.AssetScope.USER).id();
            database.save(file.parent().child("assets.json"));
            var asset = gameObjectAsset();
            asset.entities.truncate(1);
            asset.entities.add(sprite(2, 1, white, 0, 0, 80, 40, 0xff0000ff));
            asset.entities.add(sprite(3, 1, white, 20, 0, 40, 40, 0x0000ffff));
            var parent = sprite(4, 1, white, 120, 50, 0, 0, 0xffffffff);
            parent.assetRef = null;
            parent.renderMaterial = null;
            parent.gameObject = new GameObjectAsset.GameObjectData();
            parent.transform.rotationRad = (float) Math.PI / 2;
            parent.transform.scaleX = parent.transform.scaleY = .5f;
            asset.entities.add(parent);
            asset.entities.add(sprite(5, 4, white, 0, 0, 40, 20, 0x00ff0080));
            var hidden = sprite(6, 1, white, 5000, 5000, 100, 100, 0xffffffff);
            hidden.visibility.visible = false;
            asset.entities.add(hidden);
            var effect = sprite(7, 1, particle, 10000, 10000, 1000, 1000, 0xffffffff);
            effect.meta.kind = "PARTICLE";
            asset.entities.add(effect);
            FileHandle source = file.parent().child("gameobjects/Assembly.gameobject");
            new GameObjectAssetLoader().save(source, asset);
            open(studio, file);
            studio.render();
            var context = studio.getSceneEditorContext();
            int count = context.world().getAspectSubscriptionManager().get(Aspect.all()).getEntities().size();
            boolean dirty = context.isDirty();
            int cursor = context.historyManager().getCursor();
            Object bundle = field(studio.getCanvas().getGpuSnapshotManager(), "boundSnapshot");
            var borrowed = studio.getCanvas().getAssetVisualResolver().resolveFirst(white, null).texture();
            var minFilter = borrowed.getMinFilter();
            var magFilter = borrowed.getMagFilter();
            FrameBuffer outer = new FrameBuffer(Pixmap.Format.RGBA8888, 32, 32, false);
            outer.begin();
            Gdx.gl.glClearColor(.2f, .4f, .6f, 1);
            Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);
            int framebuffer = glInt(GL20.GL_FRAMEBUFFER_BINDING);
            Gdx.gl.glBindFramebuffer(com.badlogic.gdx.graphics.GL30.GL_READ_FRAMEBUFFER, 0);
            try {
                var capture = GameObjectPreviewCapture.capture(asset, file.parent(), database,
                        studio.getCanvas().getAtlasService(), studio.getCanvas().getAssetVisualResolver(), 256, true);
                try {
                    assertTrue(capture.width() < 150);
                    assertTrue(capture.height() < 100);
                    assertTrue(capture.region().getTexture().getWidth() <= 256);
                    capture.readPixels();
                    assertEquals(framebuffer, glInt(GL20.GL_FRAMEBUFFER_BINDING));
                    assertEquals(0, glInt(com.badlogic.gdx.graphics.GL30.GL_READ_FRAMEBUFFER_BINDING));
                    Gdx.gl.glBindFramebuffer(com.badlogic.gdx.graphics.GL30.GL_READ_FRAMEBUFFER, framebuffer);
                    Pixmap outerPixels = Pixmap.createFromFrameBuffer(0, 0, 1, 1);
                    try {
                        assertEquals(0x336699ff, outerPixels.getPixel(0, 0));
                    } finally {
                        outerPixels.dispose();
                    }
                } finally {
                    capture.dispose();
                }
            } finally {
                outer.end();
                outer.dispose();
            }
            FileHandle preview = StudioFs.requireGameObjectPreviewFile(ProjectConfig.getInstance(), "Assembly");
            studio.getGameObjectThumbnails().regenerate(source, preview);
            drain(studio, false);
            BufferedImage image = ImageIO.read(preview.file());
            assertTrue(image.getWidth() <= 256 && image.getHeight() <= 256);
            assertTrue(image.getWidth() > image.getHeight());
            assertEquals(0, image.getRGB(0, 0));
            // Bounds are [0,120] x [0,70], centered with equal margins in world pixels.
            assertColor(0xffff0000, at(image, 120, 70, 10, 20));
            assertColor(0xff0000ff, at(image, 120, 70, 30, 20));
            assertColor(0x8000ff00, at(image, 120, 70, 115, 60));
            assertEquals(count, context.world().getAspectSubscriptionManager().get(Aspect.all()).getEntities().size());
            assertEquals(cursor, context.historyManager().getCursor());
            assertEquals(dirty, context.isDirty());
            assertSame(context, studio.getCanvas().getAttachedSceneContext());
            assertSame(bundle, field(studio.getCanvas().getGpuSnapshotManager(), "boundSnapshot"));
            assertEquals(minFilter, borrowed.getMinFilter());
            assertEquals(magFilter, borrowed.getMagFilter());
            assertFalse(studio.getCanvas().getAtlasService().isPackRequested());
            // Saved-only capture: unsaved edits cannot leak into a persistent thumbnail.
            var document = studio.openGameObject(source.path());
            int entity = document.context().world().getAspectSubscriptionManager()
                    .get(Aspect.all(games.pixscape.runtime.component.AssetRefComponent.class)).getEntities().get(0);
            document.context().world().getMapper(games.pixscape.runtime.component.TintComponent.class).get(entity).rgba = 0xffffffff;
            studio.getGameObjectThumbnails().regenerate(source, preview);
            drain(studio, false);
            assertColor(0xffff0000, at(ImageIO.read(preview.file()), 120, 70, 10, 20));
            var save = StudioApplicationAdapter.class.getDeclaredMethod("saveGameObjectDocument", document.getClass());
            save.setAccessible(true);
            save.invoke(studio, document);
            EventFlow.i().flush();
            drain(studio, false);
            assertColor(0xffffffff, at(ImageIO.read(preview.file()), 120, 70, 10, 20));
            // Particle-only compositions persist an empty marker, without resolving the missing effect.
            asset.entities.truncate(1);
            asset.entities.add(effect);
            new GameObjectAssetLoader().save(source, asset);
            studio.getGameObjectThumbnails().regenerate(source, preview);
            drain(studio, false);
            assertEquals(128, ImageIO.read(preview.file()).getWidth());
            long captures = studio.getGameObjectThumbnails().metrics().captures();
            studio.getGameObjectThumbnails().watch(source, preview, this, ignored -> { });
            drain(studio, false);
            assertEquals(captures, studio.getGameObjectThumbnails().metrics().captures());
        });
    }

    @Test
    public void savedAnimationFrameFlipAndReimportInvalidateOnlyDependentPixels() throws Exception {
        withStudio(700, (studio, root) -> {
            FileHandle file = project(studio, root.child("animation"));
            int white = addImage(file.parent(), "white", 8, 8);
            writeWhite(file.parent().child("orig/images/white.png"));
            var db = AssetMetaDatabase.load(file.parent().child("assets.json"));
            var animation = (games.pixscape.studio.asset.AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION,
                    "animations/pattern", "orig/animations/pattern", AssetMeta.AssetScope.USER);
            games.pixscape.studio.service.asset.StudioAnimationAssets.initializeImportedFrames(animation, 2);
            animation.clips.get("default").flipX = true;
            animation.clips.get("default").start = 1;
            db.save(file.parent().child("assets.json"));
            FileHandle frames = file.parent().child(animation.sourceRelPath());
            writeWhite(frames.child("0.png"));
            Pixmap pattern = new Pixmap(8, 8, Pixmap.Format.RGBA8888);
            try {
                pattern.setColor(1, 0, 0, 1);
                pattern.fillRectangle(0, 0, 4, 4);
                pattern.setColor(0, 1, 0, 1);
                pattern.fillRectangle(4, 0, 4, 4);
                pattern.setColor(0, 0, 1, 1);
                pattern.fillRectangle(0, 4, 4, 4);
                pattern.setColor(1, 1, 0, 1);
                pattern.fillRectangle(4, 4, 4, 4);
                PixmapIO.writePNG(frames.child("1.png"), pattern);
            } finally {
                pattern.dispose();
            }
            var asset = gameObjectAsset();
            asset.entities.truncate(1);
            var sprite = sprite(2, 1, animation.id(), 0, 40, 40, 40, 0xffffffff);
            sprite.transform.scaleY = -1;
            sprite.animation = new GameObjectAsset.AnimationData();
            sprite.animation.animationAssetIds.add(animation.id());
            sprite.animation.currentClip = "default";
            sprite.animation.frame = 1;
            sprite.animation.playing = true;
            sprite.animation.fps = 12;
            asset.entities.add(sprite);
            var loader = new GameObjectAssetLoader();
            FileHandle source = file.parent().child("gameobjects/Animated.gameobject");
            loader.save(source, asset);
            asset.entities.set(1, sprite(2, 1, white, 0, 0, 40, 40, 0xffffffff));
            FileHandle other = file.parent().child("gameobjects/Other.gameobject");
            loader.save(other, asset);
            open(studio, file);
            FileHandle preview = StudioFs.requireGameObjectPreviewFile(ProjectConfig.getInstance(), "Animated");
            FileHandle otherPreview = StudioFs.requireGameObjectPreviewFile(ProjectConfig.getInstance(), "Other");
            var service = studio.getGameObjectThumbnails();
            service.watch(source, preview, this, ignored -> { });
            service.watch(other, otherPreview, this, ignored -> { });
            drain(studio, false);
            BufferedImage image = ImageIO.read(preview.file());
            assertColor(0xffffff00, at(image, 40, 40, 10, 30));
            assertColor(0xff0000ff, at(image, 40, 40, 30, 30));
            assertColor(0xff00ff00, at(image, 40, 40, 10, 10));
            assertColor(0xffff0000, at(image, 40, 40, 30, 10));
            byte[] unchanged = otherPreview.readBytes();
            animation.clips.get("default").flipX = false;
            studio.getSceneService().saveAnimationAssetClips(animation.sourceRelPath(), animation, 2);
            EventFlow.i().flush();
            drain(studio, false);
            assertEquals(3, service.metrics().captures());
            assertColor(0xff0000ff, at(ImageIO.read(preview.file()), 40, 40, 10, 30));
            writeWhite(frames.child("1.png"));
            studio.getCanvas().importedAssetPixelsChanged(java.util.Set.of(animation.id()));
            EventFlow.i().flush();
            drain(studio, false);
            assertEquals(4, service.metrics().captures());
            assertColor(0xffffffff, at(ImageIO.read(preview.file()), 40, 40, 10, 30));
            assertArrayEquals(unchanged, otherPreview.readBytes());
        });
    }

    @Test
    public void hundredActualThumbnailsKeepWidgetsSelectionGhostsAndGpuBundleStable() throws Exception {
        withStudio(700, (studio, root) -> {
            // The fixture renders this scenario inside the first LWJGL callback (whose delta is zero).
            var delta = com.badlogic.gdx.backends.lwjgl3.Lwjgl3Graphics.class.getDeclaredField("deltaTime");
            delta.setAccessible(true);
            delta.setFloat(Gdx.graphics, 1f / 60);
            FileHandle file = project(studio, root.child("hundred"));
            int white = addImage(file.parent(), "white", 8, 8);
            writeWhite(file.parent().child("orig/images/white.png"));
            var database = AssetMetaDatabase.load(file.parent().child("assets.json"));
            var animationMeta = (games.pixscape.studio.asset.AnimationAssetMeta) database.registerIfAbsent(
                    AssetType.ANIMATION, "animations/live", "orig/animations/live", AssetMeta.AssetScope.USER);
            games.pixscape.studio.service.asset.StudioAnimationAssets.initializeImportedFrames(animationMeta, 2);
            database.save(file.parent().child("assets.json"));
            writeWhite(file.parent().child("orig/animations/live/0.png"));
            writeWhite(file.parent().child("orig/animations/live/1.png"));
            var asset = gameObjectAsset();
            asset.entities.truncate(1);
            asset.entities.add(sprite(2, 1, white, 0, 0, 960, 180, 0xff0000ff));
            for (int i = 0; i < 100; i++) {
                new GameObjectAssetLoader().save(file.parent().child("gameobjects/Object" + i + ".gameobject"), asset);
            }
            open(studio, file);
            var world = studio.getSceneEditorContext().world();
            int animatedEntity = world.create();
            var animation = world.getMapper(games.pixscape.runtime.component.AnimationComponent.class).create(animatedEntity);
            animation.currentClip = "default";
            animation.playing = animation.loop = true;
            animation.fps = 12;
            var reference = world.getMapper(games.pixscape.runtime.component.AssetRefComponent.class).create(animatedEntity);
            reference.assetId = animationMeta.id();
            reference.atlasTag = "";
            world.getMapper(games.pixscape.runtime.component.TextureRegionComponent.class).create(animatedEntity);
            world.getMapper(games.pixscape.runtime.component.RenderMaterialComponent.class).create(animatedEntity);
            studio.render();
            assertEquals(0, studio.getGameObjectThumbnails().metrics().captures());
            var tree = (FolderTreeView) field(studio.getAssetsPanel(), "treeView");
            var folder = new AssetNode(AssetNode.Kind.FOLDER, AssetNode.Root.GAME_OBJECTS, "", "", null);
            long start = System.nanoTime();
            long frames = 0, maxFrame = 0;
            tree.selectFolder(folder);
            // Settle the initial responsive layout before observing stable tile identities.
            for (int i = 0; i < 2; i++) {
                long frameStart = System.nanoTime();
                studio.render();
                maxFrame = Math.max(maxFrame, System.nanoTime() - frameStart);
                frames++;
            }
            var thumbs = (AssetsThumbsView) field(studio.getAssetsPanel(), "thumbsView");
            var tiles = (Array<?>) field(thumbs, "tileWidgets");
            Actor first = (Actor) tiles.first();
            Actor image = ((Group) first).getChildren().first();
            var restoreSelection = AssetsThumbsView.class.getDeclaredMethod("restoreAssetSelection", AssetNode.class);
            restoreSelection.setAccessible(true);
            restoreSelection.invoke(thumbs, first.getUserObject());
            var addSelection = AssetsThumbsView.class.getDeclaredMethod("addToSelection", AssetNode.class);
            addSelection.setAccessible(true);
            addSelection.invoke(thumbs, ((Actor) tiles.get(1)).getUserObject());
            var scroll = (com.kotcrab.vis.ui.widget.VisScrollPane) field(thumbs, "scroll");
            scroll.setScrollY(50);
            scroll.updateVisualScroll();
            long frameStart = System.nanoTime();
            studio.render();
            maxFrame = Math.max(maxFrame, System.nanoTime() - frameStart);
            frames++;
            float scrollBefore = scroll.getScrollY();
            Object bundle = field(studio.getCanvas().getGpuSnapshotManager(), "boundSnapshot");
            int history = studio.getSceneEditorContext().historyManager().getCursor();
            double animationTime = animation.stateTime;
            int entityCount = world.getAspectSubscriptionManager().get(Aspect.all()).getEntities().size();
            var build = AssetsThumbsView.class.getDeclaredMethod("buildPayload", AssetNode.class);
            build.setAccessible(true);
            var ghost = (games.pixscape.studio.ui.asset.dnd.DragPayload) build.invoke(thumbs, first.getUserObject());
            assertNotNull(ghost.ghostPixmap);
            byte[] scenePixels = centerPixels();
            while (!studio.getGameObjectThumbnails().isIdle() && System.nanoTime() - start < 90_000_000_000L) {
                long before = studio.getGameObjectThumbnails().metrics().captures();
                frameStart = System.nanoTime();
                studio.render();
                maxFrame = Math.max(maxFrame, System.nanoTime() - frameStart);
                assertTrue(studio.getGameObjectThumbnails().metrics().captures() - before <= 1);
                frames++;
                Thread.sleep(1);
            }
            assertTrue(studio.getGameObjectThumbnails().isIdle());
            var metrics = studio.getGameObjectThumbnails().metrics();
            assertEquals(100, metrics.captures());
            assertEquals(100, metrics.published());
            assertEquals(0, metrics.failed());
            assertSame(tiles, field(thumbs, "tileWidgets"));
            assertSame(first, tiles.first());
            assertSame(image, ((Group) first).getChildren().first());
            assertSame(first.getUserObject(), thumbs.getSelectedNode());
            assertEquals(2, ((Array<?>) field(thumbs, "selectedNodes")).size);
            assertEquals(scrollBefore, scroll.getScrollY(), .01f);
            assertSame(bundle, field(studio.getCanvas().getGpuSnapshotManager(), "boundSnapshot"));
            assertEquals(history, studio.getSceneEditorContext().historyManager().getCursor());
            assertTrue("Scene animation keeps advancing", animation.stateTime > animationTime);
            assertEquals(entityCount, world.getAspectSubscriptionManager().get(Aspect.all()).getEntities().size());
            assertArrayEquals("Canvas pixels remain intact", scenePixels, centerPixels());
            assertTrue(ghost.ghostPixmap.getWidth() > 0);
            ghost.ghostPixmap.getPixel(0, 0);
            ghost.ghostPixmap.dispose();
            var reset = AssetsThumbsView.class.getDeclaredMethod("resetCursor");
            reset.setAccessible(true);
            reset.invoke(null);
            BufferedImage png = ImageIO.read(file.parent().child("gameobjects/Object0.preview.png").file());
            assertEquals(256, png.getWidth());
            assertTrue(png.getHeight() < 80);
            System.out.printf(java.util.Locale.ROOT,
                    "THUMBNAILS captures=%d meanMs=%.3f maxMs=%.3f setupMeanMs=%.3f setupMaxMs=%.3f workerMs=%.3f wallMs=%.3f frames=%d maxEditorFrameMs=%.3f textureBytes=%d peakTextureBytes=%d%n",
                    metrics.captures(), metrics.captureNanos() / 1e6 / metrics.captures(), metrics.maxCaptureNanos() / 1e6,
                    metrics.setupNanos() / 1e6 / metrics.captures(), metrics.maxSetupNanos() / 1e6,
                    metrics.workerNanos() / 1e6, (System.nanoTime() - start) / 1e6, frames, maxFrame / 1e6,
                    metrics.textureBytes(), metrics.peakTextureBytes());
            tree.selectFolder(folder);
            drain(studio, true);
            assertEquals(100, studio.getGameObjectThumbnails().metrics().captures());
            // The context command uses the same queue and keeps both selection and scroll state.
            first = (Actor) tiles.first();
            restoreSelection.invoke(thumbs, first.getUserObject());
            addSelection.invoke(thumbs, ((Actor) tiles.get(1)).getUserObject());
            var menuMethod = AssetsThumbsView.class.getDeclaredMethod("showAssetContextMenu", AssetNode.class, float.class, float.class);
            menuMethod.setAccessible(true);
            menuMethod.invoke(thumbs, first.getUserObject(), 20f, 20f);
            var menu = (Group) field(thumbs, "activeAssetMenu");
            Actor regenerate = menu.findActor("regenerateGameObjectThumbnails");
            assertNotNull(regenerate);
            float beforeCommandScroll = scroll.getScrollY();
            for (var listener : regenerate.getListeners()) {
                if (listener instanceof com.badlogic.gdx.scenes.scene2d.utils.ClickListener click) {
                    click.clicked(new com.badlogic.gdx.scenes.scene2d.InputEvent(), 0, 0);
                }
            }
            menu.remove();
            drain(studio, true);
            assertEquals(102, studio.getGameObjectThumbnails().metrics().captures());
            assertSame(first, tiles.first());
            assertSame(first.getUserObject(), thumbs.getSelectedNode());
            assertEquals(2, ((Array<?>) field(thumbs, "selectedNodes")).size);
            assertEquals(beforeCommandScroll, scroll.getScrollY(), .01f);
            assertEquals(history, studio.getSceneEditorContext().historyManager().getCursor());
            studio.getGameObjectThumbnails().bindProject(null);
            assertEquals(0, studio.getGameObjectThumbnails().metrics().textureBytes());
        });
    }

    private static void drain(StudioApplicationAdapter studio, boolean render) throws Exception {
        long start = System.nanoTime();
        while (!studio.getGameObjectThumbnails().isIdle() && System.nanoTime() - start < 30_000_000_000L) {
            if (render) {
                studio.render();
            } else {
                EventFlow.i().flush();
                studio.getGameObjectThumbnails().update();
            }
            Thread.sleep(1);
        }
        assertTrue("Thumbnail worker completed", studio.getGameObjectThumbnails().isIdle());
    }

    private static byte[] centerPixels() {
        return com.badlogic.gdx.utils.ScreenUtils.getFrameBufferPixels(
                Gdx.graphics.getBackBufferWidth() / 2 - 16,
                Gdx.graphics.getBackBufferHeight() / 2 - 16, 32, 32, false);
    }

    private static int at(BufferedImage image, int width, int height, int x, int y) {
        return image.getRGB((image.getWidth() - width) / 2 + x, image.getHeight() - 1 - ((image.getHeight() - height) / 2 + y));
    }

    private static void assertColor(int expected, int actual) {
        for (int shift : new int[]{0, 8, 16, 24}) {
            assertEquals(Integer.toHexString(actual), expected >>> shift & 255, actual >>> shift & 255, 3);
        }
    }

    private static int glInt(int name) {
        var buffer = BufferUtils.newIntBuffer(1);
        Gdx.gl.glGetIntegerv(name, buffer);
        return buffer.get(0);
    }

    private static void writeWhite(FileHandle file) {
        Pixmap pixels = new Pixmap(8, 8, Pixmap.Format.RGBA8888);
        try {
            pixels.setColor(1, 1, 1, 1);
            pixels.fill();
            PixmapIO.writePNG(file, pixels);
        } finally {
            pixels.dispose();
        }
    }

    private static GameObjectAsset.GameObjectEntityData sprite(int id, int parent, int image,
                                                              float x, float y, float width, float height, int rgba) {
        var data = new GameObjectAsset.GameObjectEntityData();
        data.sourceEntityId = id;
        data.parentSourceEntityId = parent;
        data.transform = new GameObjectAsset.TransformData();
        data.transform.x = x;
        data.transform.y = y;
        data.transform.scaleX = data.transform.scaleY = 1;
        data.entityIndex = new GameObjectAsset.EntityIndexData();
        data.entityIndex.zIndex = id;
        data.meta = new GameObjectAsset.MetaData();
        data.meta.kind = "SPRITE";
        data.visibility = new GameObjectAsset.VisibilityData();
        data.visibility.visible = true;
        data.boundsFlags = new GameObjectAsset.BoundsFlagsData();
        data.boundsFlags.hasAabb = data.boundsFlags.hasObb = true;
        data.dimensions = new GameObjectAsset.DimensionsData();
        data.dimensions.width = width;
        data.dimensions.height = height;
        data.renderMaterial = new GameObjectAsset.RenderMaterialData();
        data.renderMaterial.blendModeId = games.pixscape.runtime.render.BlendMode.ALPHA.id;
        data.renderMaterial.shaderIdx = games.pixscape.runtime.service.ShaderRegistry.indexOf(
                games.pixscape.runtime.render.ShaderMode.TEXTURE_ARRAY.defaultShaderName());
        data.assetRef = new GameObjectAsset.AssetRefData();
        data.assetRef.assetId = image;
        data.tint = new GameObjectAsset.TintData();
        data.tint.rgba = rgba;
        return data;
    }
}
