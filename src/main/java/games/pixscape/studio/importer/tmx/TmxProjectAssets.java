package games.pixscape.studio.importer.tmx;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationsMetaDatabase;
import games.pixscape.studio.io.AtomicDirectoryPublication;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.studio.service.ProjectFileCleanupService;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Append-only project publication. Never owns a scene, project metadata or an atlas. */
public final class TmxProjectAssets implements AutoCloseable {
    private final FileHandle project;
    private final AssetMetaDatabase live;
    private final int previousSize;
    private final int previousAnimations;
    private final List<FileHandle> created = new ArrayList<>();
    private final List<FileHandle> parents = new ArrayList<>();
    private final Map<FileHandle, byte[]> snapshots = new LinkedHashMap<>();
    private boolean committed;
    private boolean appended;

    public final FileHandle staging;
    public final AssetMetaDatabase catalog;
    public final TileAnimationsMetaDatabase animations = new TileAnimationsMetaDatabase();

    public TmxProjectAssets(FileHandle project, AssetMetaDatabase live, TileAnimationsMetaDatabase current) {
        this.project = project;
        this.live = live;
        previousSize = live.size();
        catalog = AssetMetaDatabase.fromSnapshotJson(live.toSnapshotJson());
        animations.version = current.version;
        animations.animations.addAll(current.animations);
        previousAnimations = animations.animations.size;
        staging = AtomicDirectoryPublication.createCandidate(project.child("tmx"));
    }

    public boolean animationsChanged() {
        return previousAnimations != animations.animations.size;
    }

    public void publish() {
        if (previousSize == catalog.size() && !animationsChanged()) {
            return;
        }
        publishSources(StudioFs.DIR_ORIG_TILES);
        publishSources(StudioFs.DIR_ORIG_IMAGES);
        catalog.save(snapshot(StudioFs.FILE_ASSETS_JSON));
        if (animationsChanged()) {
            TileAnimationsIO.save(animations, snapshot(RuntimeFs.FILE_TILE_ANIMATIONS_JSON));
        }
        live.appendImportedAssets(catalog);
        appended = true;
    }

    private FileHandle snapshot(String path) {
        FileHandle target = project.child(path);
        for (String suffix : List.of("", ".bak", ".back")) {
            FileHandle file = project.child(path + suffix);
            snapshots.put(file, ProjectFileCleanupService.snapshotFile(file));
        }
        return target;
    }

    private void publishSources(String directory) {
        FileHandle root = project.child(directory);
        for (FileHandle source : staging.child(directory).list()) {
            FileHandle target = root.child(source.name());
            try {
                if (!root.exists()) {
                    if (!root.parent().exists()) {
                        parents.add(root.parent());
                    }
                    root.mkdirs();
                    parents.add(root);
                }
                // Refuse even uncatalogued destination files. Never overwrite another asset.
                Files.move(source.file().toPath(), target.file().toPath());
                created.add(target);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot publish imported source " + target, failure);
            }
        }
    }

    public void commit() {
        committed = true;
    }

    @Override
    public void close() {
        try {
            if (!committed) {
                if (appended) {
                    live.rollbackAppendedAssets(previousSize);
                }
                for (var file : created.reversed()) {
                    if (file.isDirectory()) {
                        file.deleteDirectory();
                    } else {
                        file.delete();
                    }
                }
                for (var parent : parents.reversed()) {
                    if (parent.list().length == 0) {
                        parent.delete();
                    }
                }
                snapshots.forEach(ProjectFileCleanupService::restoreFileFromSnapshot);
            }
        } finally {
            AtomicDirectoryPublication.discardCandidate(staging);
        }
    }
}
