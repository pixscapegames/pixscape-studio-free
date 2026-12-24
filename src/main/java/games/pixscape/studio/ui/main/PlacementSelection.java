package games.pixscape.studio.ui.main;

import com.badlogic.gdx.utils.IntSet;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.property.SceneBatch;

import java.util.ArrayList;
import java.util.List;

/** A modal edit belongs to one attachment and one set of durable identities. */
final class PlacementSelection {
    private final SceneEditorDocument document;
    private final SceneEditorContext context;
    private final long generation;
    private final int attachment;
    final long revision;
    private final IntSet stableIds = new IntSet();
    final List<SceneBatch.Reference> targets = new ArrayList<>();

    PlacementSelection(SceneEditorDocument document) {
        this.document = document;
        context = document.context();
        generation = context.generation();
        attachment = context.attachCount();
        revision = context.historyManager().getMutationRevision();
        for (int entity : context.selectionService().getSelectionSnapshot().toArray()) {
            int id = context.identityRegistry().getStableId(entity);
            stableIds.add(id);
            targets.add(new SceneBatch.Existing(id));
        }
    }

    boolean current(StudioApplicationAdapter app) {
        if (document != app.getEditorDocumentManager().activeDocument() || document.isClosed()
                || !app.getCanvas().isAttached(context) || document.context() != context
                || generation != context.generation() || attachment != context.attachCount()
                || revision != context.historyManager().getMutationRevision() || !context.historyManager().isIdle()) {
            return false;
        }
        var selection = context.selectionService().getSelectionSnapshot();
        if (selection.size != stableIds.size || selection.size == 0) {
            return false;
        }
        var registry = context.identityRegistry();
        for (int i = 0; i < selection.size; i++) {
            int entity = selection.get(i);
            int stable = registry.getStableId(entity);
            if (stable <= 0 || !stableIds.contains(stable) || registry.findByStableId(stable) != entity) {
                return false;
            }
        }
        return true;
    }
}
