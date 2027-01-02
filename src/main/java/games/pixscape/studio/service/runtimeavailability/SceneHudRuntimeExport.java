package games.pixscape.studio.service.runtimeavailability;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.Json;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.badlogic.gdx.utils.JsonWriter;
import games.pixscape.runtime.hud.HudBitmapFontResource;
import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.HudScreenAssetId;
import games.pixscape.runtime.hud.document.HudDocumentCodec;
import games.pixscape.runtime.hud.document.HudDocumentValidator;
import games.pixscape.runtime.hud.document.HudImageReferences;
import games.pixscape.runtime.hud.document.HudImageSource;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.AtomicDirectoryPublication;
import games.pixscape.studio.io.StudioFs;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;

/**
 * Saved documents only. Capture accepted Studio pages privately before any new pack.
 */
public final class SceneHudRuntimeExport {
    private final SceneHudAtlasBuilder builder;

    public SceneHudRuntimeExport() {
        this(new SceneHudAtlasBuilder());
    }

    SceneHudRuntimeExport(SceneHudAtlasBuilder builder) {
        this.builder = Objects.requireNonNull(builder);
    }

    /**
     * UI precondition: export reads saved files for every authored HUD screen.
     */
    public static void requireSavedDocuments(FileHandle project, ProjectConfig config,
                                             Iterable<String> dirtyScreenIds) {
        var selected = authoredScreenIds(project);
        for (String name : config.getSceneNames()) selected.addAll(SceneHudRoots.collect(config.getSceneMeta(name)));
        for (String id : dirtyScreenIds)
            if (selected.contains(HudScreenAssetId.normalize(id)))
                throw new CancellationException("Save selected HUD screen '" + HudScreenAssetId.normalize(id)
                        + "' before exporting runtime.");
    }

    private static TreeSet<String> authoredScreenIds(FileHandle project) {
        var ids = new TreeSet<String>();
        FileHandle hudDirectory = project.child(HudScreenAssetId.DIRECTORY);
        if (hudDirectory.exists()) for (FileHandle descriptor : hudDirectory.list(
                HudScreenAsset.EXTENSION.substring(1))) {
            if (!descriptor.isDirectory()) ids.add(HudScreenAssetId.normalize(descriptor.nameWithoutExtension()));
        }
        return ids;
    }

    /**
     * Completes every Scene build before the caller may replace its previous Runtime export.
     */
    public PreparedExport prepare(FileHandle project, ProjectConfig config) {
        return prepare(project, config, null);
    }

    public PreparedExport prepare(FileHandle project, ProjectConfig config, SceneHudRuntimePreparationService studio) {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(config, "config");
        Map<String, List<String>> scenes = new LinkedHashMap<>();
        var allRoots = new TreeSet<String>();
        var tags = new TreeSet<String>();
        var names = new TreeSet<String>();
        for (String name : config.getSceneNames()) names.add(name);
        for (String name : names) {
            var scene = config.getSceneMeta(name);
            var roots = SceneHudRoots.collect(scene);
            if (roots.isEmpty()) continue; // Not even a white-only atlas for an empty Scene.
            String tag = SceneHudEnvironmentPaths.sceneTag(config.canonicalSceneTagFor(scene));
            if (!tags.add(tag.toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Ambiguous Scene HUD export tag: " + tag);
            scenes.put(tag, roots);
            allRoots.addAll(roots);
        }
        var standaloneRoots = authoredScreenIds(project);
        standaloneRoots.removeAll(allRoots);
        allRoots.addAll(standaloneRoots);
        if (allRoots.isEmpty()) return new PreparedExport(null, Map.of());

        var database = AssetMetaDatabase.load(project.child(StudioFs.FILE_ASSETS_JSON));
        var collector = new SceneHudDependencyCollector();
        var closure = collector.collect(project, database, List.copyOf(allRoots), List.of());
        for (String id : standaloneRoots) {
            scenes.put(standaloneTag(id), List.of(id));
        }
        // Snapshot asset/document objects once for the whole export, not separately between Scene builds.
        var screens = closure.selectedHudScreens().stream()
                .map(screen -> new SceneHudScreenSnapshot(screen.screenId(), screen.asset(), screen.document())).toList();
        FileHandle workspace = AtomicDirectoryPublication.createCandidate(project.child(StudioFs.DIR_ATLASES)
                .child("hud-export"));
        try {
            FileHandle artifacts = workspace.child("artifacts");
            var paths = new TreeMap<String, FileHandle>();
            writeDocuments(project, closure, standaloneRoots, artifacts, paths);

            // One projection per saved selection. Different selections can still require the same pixels.
            record Atlas(SceneHudPackInputPlan plan, List<String> tags) {
            }
            var groups = new LinkedHashMap<SceneHudPackFingerprint.Inputs, Atlas>();
            var selections = new LinkedHashMap<List<String>, List<String>>();
            for (var scene : scenes.entrySet()) {
                String prefix = "atlases/hud/" + scene.getKey() + "/";
                String next = paths.ceilingKey(prefix);
                if (next != null && next.startsWith(prefix)) {
                    throw new IllegalArgumentException("Authored artifact overlaps generated HUD output: " + prefix);
                }
                selections.computeIfAbsent(scene.getValue(), ignored -> new ArrayList<>()).add(scene.getKey());
            }
            for (var selection : selections.entrySet()) {
                var selected = selections.size() == 1 ? closure
                        : collector.collect(project, database, selection.getKey(), screens);
                var plan = new SceneHudPackInputProjector().project(project, selected);
                requireDrawableSources(project, selected, plan);
                var inputs = SceneHudPackFingerprint.Inputs.of(project, plan);
                groups.computeIfAbsent(inputs, ignored -> new Atlas(plan, new ArrayList<>()))
                        .tags.addAll(selection.getValue());
            }

            boolean attached = studio != null && studio.owns(project, config);
            var missing = new TreeSet<String>();
            var builds = new ArrayList<Atlas>();
            for (var group : groups.entrySet()) {
                Atlas atlas = group.getValue();
                FileHandle output = child(artifacts, "atlases/hud/" + atlas.tags.getFirst());
                if (attached) {
                    var files = studio.capturePublished(project, atlas.tags, group.getKey(), atlas.plan, output);
                    if (!files.isEmpty()) {
                        includeAtlas(paths, atlas.tags, output, files);
                        continue;
                    }
                }
                builds.add(atlas);
                missing.addAll(atlas.plan.rootIds());
            }
            if (!builds.isEmpty()) {
                var roots = List.copyOf(missing);
                var required = missing.equals(allRoots) ? closure : collector.collect(project, database, roots, screens);
                FileHandle sources = workspace.child("sources");
                String stamp = SceneHudBuildStamp.of(project, required);
                SceneHudBuildStamp.copySources(project, required, sources);
                var captured = collector.collect(sources, database, roots, screens);
                if (!stamp.equals(SceneHudBuildStamp.of(sources, captured))) {
                    throw new IllegalStateException("Scene HUD sources changed while capturing export; retry export.");
                }
                for (Atlas atlas : builds) {
                    var selected = builds.size() == 1 ? captured
                            : collector.collect(sources, database, atlas.plan.rootIds(), screens);
                    var plan = new SceneHudPackInputProjector().project(sources, selected);
                    requireDrawableSources(sources, selected, plan);
                    String outputPath = "atlases/hud/" + atlas.tags.getFirst();
                    var inputs = workspace.child("inputs").child(outputPath);
                    var manifest = new SceneHudPackInputMaterializer().materialize(sources, inputs, plan);
                    var output = child(artifacts, outputPath);
                    includeAtlas(paths, atlas.tags, output, builder.build(inputs, manifest, output).files());
                }
            }
            return new PreparedExport(workspace, paths);
        } catch (RuntimeException | Error failure) {
            try {
                AtomicDirectoryPublication.discardCandidate(workspace);
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void includeAtlas(Map<String, FileHandle> paths, List<String> tags,
                                     FileHandle output, List<String> files) {
        for (String tag : tags) {
            for (String file : files) {
                paths.put("atlases/hud/" + tag + "/" + file, output.child(file));
            }
        }
    }

    private static void writeDocuments(FileHandle project, SceneHudDependencyClosure closure,
                                       Set<String> standaloneRoots, FileHandle artifacts, Map<String, FileHandle> paths) {
        Json json = new Json();
        json.setUsePrototypes(false);
        json.setTypeName(null);
        json.setOutputType(JsonWriter.OutputType.json);
        for (var screen : closure.selectedHudScreens()) {
            var asset = standaloneRoots.contains(screen.screenId())
                    ? standaloneAsset(screen.asset(), screen.screenId()) : screen.asset();
            writeArtifact(artifacts, paths, screen.screenId() + HudScreenAsset.EXTENSION,
                    json.prettyPrint(asset).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            writeArtifact(artifacts, paths, asset.documentId,
                    new HudDocumentCodec().write(screen.document()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        for (var skin : closure.skinDependencies()) {
            for (var file : skin.files()) {
                if (file.kind() == SceneHudDependencyClosure.FileKind.SKIN_JSON
                        || file.kind() == SceneHudDependencyClosure.FileKind.BITMAP_FONT_DESCRIPTOR) {
                    writeArtifact(artifacts, paths, file.projectRelativePath(),
                            SceneHudBuildStamp.read(project, file.projectRelativePath()));
                }
            }
        }
        for (var font : closure.fontDependencies()) {
            writeArtifact(artifacts, paths,
                    HudBitmapFontResource.descriptorId(font.assetId()),
                    SceneHudBuildStamp.read(project, font.descriptorPath()));
        }
    }

    private static HudScreenAsset standaloneAsset(HudScreenAsset authored, String id) {
        HudScreenAsset exported = new HudScreenAsset();
        exported.schemaVersion = authored.schemaVersion;
        exported.documentId = authored.documentId;
        exported.skinId = authored.skinId;
        exported.textureProfileId = authored.textureProfileId;
        exported.atlasId = "atlases/hud/" + standaloneTag(id) + "/hud.atlas";
        exported.validate();
        return exported;
    }

    static String standaloneTag(String id) {
        java.util.UUID stable = java.util.UUID.nameUUIDFromBytes(
                id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return "screens/" + stable;
    }

    private static void requireDrawableSources(FileHandle sources, SceneHudDependencyClosure closure,
                                               SceneHudPackInputPlan plan) {
        // Source atlases are optional when Skin JSON or generated font/white regions supply a
        // drawable. But silently dropping an atlas needed for an undeclared region is not success.
        var generatedKeys = plan.entries().stream().map(entry -> entry.key().displayName()).toList();
        for (var screen : closure.selectedHudScreens()) {
            if (!screen.requiresSkin()) continue;
            String skinId = screen.asset().skinId.trim().replace('\\', '/');
            var skin = closure.skinDependencies().stream().filter(value -> value.skinId().equals(skinId))
                    .findFirst().orElseThrow();
            if (skin.files().stream().anyMatch(file -> file.kind() == SceneHudDependencyClosure.FileKind.SKIN_ATLAS))
                continue;
            var document = new HudDocumentValidator().validate(screen.document()).validatedDocument();
            var skinJson = new JsonReader().parse(sources.child(skinId));
            for (var node : document.nodeIndex().values()) {
                HudImageReferences.visit(node, (ignored, fieldPath, image) ->
                        requireDrawableSource(screen.screenId(), fieldPath, image,
                                generatedKeys, skinJson));
            }
        }
    }

    private static void requireDrawableSource(String screenId, String fieldPath,
                                              games.pixscape.runtime.hud.document.HudImageData image,
                                              java.util.List<String> generatedKeys, JsonValue skinJson) {
        if (image == null || image.source != HudImageSource.DRAWABLE
                || generatedKeys.contains(image.resourceName)) return;
        boolean declared = false;
        for (var section = skinJson.child; section != null; section = section.next)
            if (section.isObject() && section.has(image.resourceName)) declared = true;
        if (!declared) throw new IllegalStateException("Scene HUD root '" + screenId
                + "' field '" + fieldPath + "' is missing its source Skin atlas for DRAWABLE '"
                + image.resourceName + "'.");
    }

    private static void writeArtifact(FileHandle artifacts, Map<String, FileHandle> paths, String relative, byte[] bytes) {
        String canonical = relative.trim().replace('\\', '/');
        FileHandle target = child(artifacts, canonical);
        if (paths.containsKey(canonical)) {
            if (!Arrays.equals(target.readBytes(), bytes))
                throw new IllegalArgumentException("Conflicting authored HUD export artifact: " + canonical);
            return;
        }
        target.parent().mkdirs();
        target.writeBytes(bytes, false);
        paths.put(canonical, target);
    }

    private static FileHandle child(FileHandle root, String relative) {
        Path base = root.file().toPath().toAbsolutePath().normalize();
        Path target = base.resolve(relative).normalize();
        if (Path.of(relative).isAbsolute() || !target.startsWith(base) || target.equals(base))
            throw new IllegalArgumentException("HUD export artifact escapes its directory: " + relative);
        AtomicDirectoryPublication.rejectSymlinks(target);
        return new FileHandle(target.toFile());
    }

    /**
     * Owns a private completed candidate; only the explicit Runtime artifact set can be copied.
     */
    public static final class PreparedExport implements AutoCloseable {
        private final FileHandle workspace;
        private final Map<String, FileHandle> artifacts;
        private boolean closed;

        private PreparedExport(FileHandle workspace, Map<String, FileHandle> artifacts) {
            this.workspace = workspace;
            this.artifacts = artifacts;
        }

        public List<String> artifactPaths() {
            return List.copyOf(artifacts.keySet());
        }

        public void copyTo(FileHandle runtimeDirectory) {
            if (closed) throw new IllegalStateException("HUD export preparation is closed.");
            for (var artifact : artifacts.entrySet()) {
                FileHandle target = child(runtimeDirectory, artifact.getKey());
                target.parent().mkdirs();
                artifact.getValue().copyTo(target);
            }
        }

        @Override
        public void close() {
            if (closed) return;
            if (workspace != null) AtomicDirectoryPublication.discardCandidate(workspace);
            closed = true;
        }
    }
}
