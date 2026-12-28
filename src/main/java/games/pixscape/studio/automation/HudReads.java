package games.pixscape.studio.automation;

import com.badlogic.gdx.scenes.scene2d.ui.TextField;
import games.pixscape.runtime.hud.MaterializedHud;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.service.hud.HudAuthoringSession;
import games.pixscape.studio.service.hud.HudEditorSession;
import games.pixscape.studio.service.hud.HudOverlayGeometry;
import games.pixscape.studio.service.hud.HudOverlayGeometry.Bounds;
import games.pixscape.studio.ui.asset.dnd.DragContext;
import games.pixscape.studio.service.hud.HudEditorSession.ImageCandidate;
import games.pixscape.studio.service.hud.HudEditorSession.SkinChange;
import games.pixscape.studio.service.hud.HudInspection;
import games.pixscape.studio.service.hud.HudPropertyEdit;
import games.pixscape.studio.service.hud.HudStructureEdit;
import games.pixscape.runtime.hud.document.HudNodeKind;
import games.pixscape.studio.service.hud.HudEditSources;
import games.pixscape.studio.service.hud.HudInspection.Cell;
import games.pixscape.studio.service.hud.HudInspection.Node;
import games.pixscape.studio.service.hud.HudInspection.Row;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/** Studio-thread state owned by one existing automation session. No document listeners or retained previews. */
public final class HudReads {
    public record Query(String view, String hudRef, long revision, String nodeRef, String cellRef,
                        String kind, int offset, int limit) {
    }

    public record Images(long generation, List<ImageCandidate> candidates) {
    }

    private record Option(String key, String name, String role, boolean selected, boolean builtin) {
    }

    private record Cursor(String target, int offset, int limit, long generation, List<Option> options) {
    }

    private final EditorDocumentManager documents;
    private final Supplier<HudEditorSession> preview;
    private final Supplier<String> allocate;
    private final Function<String, RuntimeException> reject;
    private WeakReference<HudScreenEditorDocument> owner = new WeakReference<>(null);
    private WeakReference<ProjectConfig> project = new WeakReference<>(null);
    private String directory;
    private long activation;
    private long revision = -1;
    private String hudRef;
    private final Map<String, String> refs = new HashMap<>();
    private long resourceEpoch = -1;
    private final Map<String, String> targets = new HashMap<>();
    private final Map<String, Cursor> cursors = new HashMap<>();

    HudReads(EditorDocumentManager documents, Supplier<HudEditorSession> preview, Supplier<String> allocate,
             Function<String, RuntimeException> reject) {
        this.documents = documents;
        this.preview = preview;
        this.allocate = allocate;
        this.reject = reject;
    }

    private HudScreenEditorDocument verify(Query q, HudEditorSession session) {
        if (!(documents.activeDocument() instanceof HudScreenEditorDocument tab)
                || documents.find(tab.key()) != tab || tab.editSession().isClosed()) {
            throw reject.apply("NO_ACTIVE_HUD");
        }
        var config = ProjectConfig.getInstance();
        if (session == null || !session.projects(tab) || session.status() == HudEditorSession.Status.CLOSED
                || config == null || !session.projectsDirectory(config.projectDirectoryPath)) {
            throw reject.apply("BUSY");
        }
        if (owner.get() != tab || activation != documents.activationGeneration()
                || project.get() != config || !Objects.equals(directory, config.projectDirectoryPath)) {
            owner = new WeakReference<>(tab);
            project = new WeakReference<>(config);
            directory = config.projectDirectoryPath;
            activation = documents.activationGeneration();
            hudRef = allocate.get();
            revision = -1;
        }
        if (resourceEpoch != session.resourceGeneration()) {
            resourceEpoch = session.resourceGeneration();
            refs.keySet().removeIf(k -> !k.startsWith("node/") && !k.startsWith("cell/"));
            targets.values().removeIf(k -> !k.startsWith("node/") && !k.startsWith("cell/"));
            cursors.clear();
        }
        long current = tab.editSession().publicationGeneration();
        if (current != revision) {
            revision = current;
            proposal = null;
            inverse = null;
            refs.clear();
            targets.clear();
            cursors.clear();
        }
        if (!q.view.equals("screen")) {
            if (!hudRef.equals(q.hudRef)) {
                throw reject.apply("INVALID_REFERENCE");
            }
            if (q.revision != revision) {
                throw reject.apply("STALE_REVISION");
            }
        }
        return tab;
    }

    private String ref(String kind, String id) {
        return refs.computeIfAbsent(kind + "/" + id, key -> {
            if (refs.size() >= 131072) {
                throw reject.apply("DATA_LIMIT");
            }
            String value = allocate.get();
            if (kind.equals("node") || kind.equals("cell")) {
                targets.put(value, key);
            }
            return value;
        });
    }

    private String target(String kind, String ref) {
        String key = targets.get(ref);
        if (key == null || !key.startsWith(kind + "/")) {
            throw reject.apply("INVALID_REFERENCE");
        }
        return key.substring(kind.length() + 1);
    }

    public record Creation(HudNodeKind kind, String parentRef, int rows, int columns, String resourceRef) {
    }

    public record TableRequest(String operation, String otherCellRef, int logicalColumn) {
    }

    public record Resource(String field, String ref) {
    }

    public record Interaction(String operation, String dialogRef, HudNodeKind kind, String resultId,
                              Boolean close, int offset, String targetRef, String replacementRef,
                              games.pixscape.runtime.hud.document.HudWindowActionKind action) {
        boolean removesButton() {
            return dialogRef != null && operation.equals("remove");
        }
    }

    public record Update(String hudRef, long revision, String nodeRef, String cellRef,
                         List<HudPropertyEdit.Assignment<?>> fields, String previewRef, Creation creation,
                         boolean removal, TableRequest table, List<Resource> resources, Resource skin,
                         Interaction interaction) {
        public Update(String hudRef, long revision, String nodeRef, String cellRef,
                      List<HudPropertyEdit.Assignment<?>> fields, String previewRef, Creation creation,
                      boolean removal, TableRequest table, List<Resource> resources, Resource skin) {
            this(hudRef, revision, nodeRef, cellRef, fields, previewRef, creation, removal, table, resources, skin, null);
        }

        public Update {
            fields = List.copyOf(fields);
            resources = List.copyOf(resources);
        }
    }

    public record Undo(String hudRef, long revision, String token) {
    }

    private record Dependency(WeakReference<HudEditorSession> editor, WeakReference<MaterializedHud> graph,
                              long generation) {
        Dependency(HudEditorSession editor) {
            this(new WeakReference<>(editor), new WeakReference<>(editor.materializedHud()),
                    editor.resourceGeneration());
        }

        boolean matches(HudEditorSession value) {
            return editor.get() == value && graph.get() == value.materializedHud()
                    && generation == value.resourceGeneration();
        }
    }

    private record Plan(HudPropertyEdit.Plan property, HudStructureEdit.Plan structure, SkinChange skin) {
        boolean changed() {
            return skin != null ? !Objects.equals(skin.before(), skin.after()) : property == null ? structure.changed() : property.changed();
        }

        List<HudPropertyEdit.Difference> values() {
            if (skin != null) {
                return List.of(new HudPropertyEdit.Difference("skinRef", skin.before(), skin.after()));
            }
            return property == null ? structure.change().values() : property.values();
        }
    }

    private record Proposal(String ref, long expires, Dependency dependency, Plan plan, HudEditSources.Proof proof) {
    }

    private record Inverse(String token, Dependency dependency, long current, long previous,
                           String currentSkin, String previousSkin) {
    }

    private Proposal proposal;
    private Inverse inverse;

    private HudScreenEditorDocument writable(Query query, HudEditorSession editor, Runnable access) {
        access.run();
        var tab = verify(query, editor);
        if (editor.isTestMode()) {
            throw reject.apply("HUD_TEST_MODE");
        }
        available(editor);
        if (!editor.acceptsPropertyChange() || DragContext.get().peek() != null) {
            throw reject.apply("BUSY");
        }
        return tab;
    }

    private Runnable guard(Query query, HudEditorSession editor, Dependency dependency, Runnable access) {
        return () -> {
            access.run();
            if (preview.get() != editor || !dependency.matches(editor)) {
                throw reject.apply("HUD_RESOURCES_UNAVAILABLE");
            }
            writable(query, editor, access);
        };
    }

    private Map<String, Object> status(String operation, long generation, boolean dirty) {
        var result = new LinkedHashMap<String, Object>();
        result.put("operation", operation);
        result.put("hudRef", hudRef);
        result.put("revision", generation);
        result.put("dirty", dirty);
        return result;
    }

    /** One detached source set for the whole publication, including a historical IMAGE creation. */
    public record ResourceCheck(Update request, Proposal pending, Dependency dependency, String region,
                                Node node, List<HudPropertyEdit.Assignment<?>> fields, SkinChange skin,
                                HudEditSources sources) {
    }

    public ResourceCheck resourceCheck(boolean confirming, Supplier<Update> parse, Runnable access) {
        var pending = consume(confirming);
        var request = parse.get();
        var editor = preview.get();
        var tab = writable(query(request), editor, access);
        String region = null;
        Node node = null;
        var fields = new ArrayList<>(request.fields);
        SkinChange skin = null;
        if (request.creation != null) {
            region = target("image", request.creation.resourceRef);
        } else if (request.skin != null) {
            String ref = request.skin.ref;
            skin = new SkinChange(tab.asset().skinId, ref == null ? null : target("skin", ref));
        } else {
            node = tab.editSession().inspect().node(target("node", request.nodeRef));
            for (var entry : request.resources) {
                String ref = entry.ref;
                boolean tip = entry.field.startsWith("tooltip.");
                if (tip && node.tooltip() == null) {
                    throw reject.apply("INVALID_REFERENCE");
                }
                switch (entry.field) {
                    case "styleRef", "tooltip.styleRef" -> {
                        String key = target("style", ref);
                        String prefix = styleKey(node, tip, "");
                        if (!key.startsWith(prefix) && !key.equals(styleKey(node, tip, null))) {
                            throw reject.apply("INVALID_REFERENCE");
                        }
                        fields.add((tip ? HudPropertyEdit.TOOLTIP_STYLE : HudPropertyEdit.STYLE)
                                .set(key.startsWith(prefix) ? key.substring(prefix.length()) : null));
                    }
                    case "fontRef", "tooltip.fontRef" -> fields.add(
                            (tip ? HudPropertyEdit.TOOLTIP_FONT : HudPropertyEdit.FONT)
                                    .set(ref == null ? null : Integer.valueOf(target("font", ref))));
                    default -> {
                        var slot = HudInspection.ImageButtonImageSlot.valueOf(entry.field.substring("images.".length()));
                        fields.add(HudPropertyEdit.image(slot).set(ref == null ? null : target("image", ref)));
                    }
                }
            }
        }
        return new ResourceCheck(request, pending, new Dependency(editor), region, node, List.copyOf(fields), skin,
                editor.editSources(region, fields, skin));
    }

    private Object external(ResourceCheck stage, String field, Object value) {
        if (field.equals("targetRef") && value != null) {
            return ref("node", (String) value);
        }
        if (field.equals("skinRef")) {
            return value == null ? null : ref("skin", value.toString());
        }
        if (field.equals("styleRef") || field.equals("tooltip.styleRef")) {
            return ref("style", styleKey(stage.node, field.equals("tooltip.styleRef"), (String) value));
        }
        if (field.equals("tooltip.removedStyleRef") && value != null) {
            return ref("style", styleKey(stage.node, true, (String) value));
        }
        if ((field.equals("fontRef") || field.equals("tooltip.fontRef")) && value != null) {
            return ref("font", value.toString());
        }
        if (field.startsWith("images.") && value != null) {
            return ref("image", value.toString());
        }
        return value;
    }

    private static Query query(Update request) {
        return new Query("node", request.hudRef, request.revision, request.nodeRef, request.cellRef, null, 0, 1);
    }

    private Proposal consume(boolean confirming) {
        var pending = proposal;
        if (confirming) {
            proposal = null;
        }
        return pending;
    }

    /** Consume a confirmation before resolution. A failed or superseded confirmation cannot be replayed. */
    public Map<String, Object> update(boolean confirming, Supplier<Update> parse, ResourceCheck stage,
                                      HudEditSources.Proof proof, Runnable access,
                                      java.util.function.Consumer<Map<String, Object>> bound) {
        var pending = stage == null ? consume(confirming) : stage.pending;
        Update request = stage == null ? parse.get() : stage.request;
        var editor = preview.get();
        var query = query(request);
        var tab = writable(query, editor, access);
        var history = tab.editSession();
        boolean cell = request.cellRef != null;
        var dependency = new Dependency(editor);
        var check = guard(query, editor, dependency, access);
        if (confirming && (pending == null || !pending.ref.equals(request.previewRef)
                || System.nanoTime() - pending.expires >= 0 || !pending.dependency.matches(editor))) {
            throw reject.apply("INVALID_PREVIEW");
        }
        if (stage != null && (!stage.dependency.matches(editor) || proposal != (confirming ? null : pending)
                || !proof.current() || !proof.sources().equals(editor.editSources(stage.region, stage.fields, stage.skin)))
                || confirming && !Objects.equals(pending.proof, proof)
                || stage == null && (!request.resources.isEmpty() || request.skin != null)) {
            throw reject.apply("INVALID_PREVIEW");
        }
        var fields = stage == null ? request.fields : stage.fields;
        Plan plan;
        String initialSkin = tab.asset().skinId;
        if (request.skin != null) {
            plan = new Plan(null, null, stage.skin);
            if (confirming && !plan.equals(pending.plan)) {
                throw reject.apply("INVALID_PREVIEW");
            }
            if (!confirming) {
                try {
                    editor.changeSkin(stage.skin, true, check);
                } catch (games.pixscape.studio.service.hud.HudEditRejectedException incompatible) {
                    throw reject.apply("INCOMPATIBLE_HUD_SKIN");
                }
            }
        } else if (request.creation != null || request.removal || request.table != null || request.interaction != null) {
            HudStructureEdit edit;
            if (request.interaction != null) {
                edit = interaction(request.interaction, request.nodeRef, fields);
            } else if (request.table != null) {
                edit = grid(request.cellRef, request.table);
            } else if (request.removal) {
                edit = new HudStructureEdit.Remove(target("node", request.nodeRef));
            } else {
                var create = request.creation;
                var image = stage == null ? null : proof.image(stage.region);
                edit = new HudStructureEdit.Create(create.kind,
                        cell ? null : target("node", create.parentRef), cell ? target("cell", request.cellRef) : null,
                        create.rows, create.columns, image, fields);
            }
            if (confirming && (pending.plan.structure == null || !pending.plan.structure.edit().equals(edit))) {
                throw reject.apply("INVALID_PREVIEW");
            }
            plan = confirming ? pending.plan : new Plan(null, editor.previewStructure(edit, check), null);
        } else {
            String id = cell ? target("cell", request.cellRef) : target("node", request.nodeRef);
            if (!cell && !confirming) {
                var node = stage == null ? history.inspect().node(id) : stage.node;
                if (node != null && node.choices() != null) {
                    bound.accept(Map.of("node", describe(node, "available")));
                }
            }
            var edit = new HudPropertyEdit(id, cell, fields);
            if (confirming && (pending.plan.property == null || !pending.plan.property.edit().equals(edit))) {
                throw reject.apply("INVALID_PREVIEW");
            }
            plan = confirming ? pending.plan : new Plan(editor.previewProperties(edit, check), null, null);
        }
        var result = status(confirming ? "applied" : "preview", revision, history.isDirty());
        result.put("changed", plan.changed());
        result.put("layoutMayChange", plan.changed());
        var requested = new HashSet<String>();
        if (request.skin != null) {
            requested.add("skinRef");
        }
        for (var assignment : fields) {
            requested.add(assignment.field().name());
        }
        if (request.interaction != null) {
            var interaction = request.interaction;
            if (interaction.action != null) {
                requested.add("windowAction");
            }
            if (interaction.targetRef != null) {
                requested.add("targetRef");
            }
            if (interaction.resultId != null) {
                requested.add("resultId");
            }
            if (interaction.close != null) {
                requested.add("closeAfterActivation");
            }
        }
        // Leave room for node metadata when reading back a nearly full choices page.
        if (!confirming && requested.contains("items")) {
            for (var value : plan.values()) {
                if (value.field().equals("items")) {
                    bound.accept(Map.of("choices", value.after()));
                }
            }
        }
        result.put("values", plan.values().stream().map(value -> {
            var field = new LinkedHashMap<String, Object>();
            field.put("field", value.field());
            field.put("before", external(stage, value.field(), value.before()));
            field.put("after", external(stage, value.field(), value.after()));
            field.put("changed", value.changed());
            field.put("derived", !requested.contains(value.field()));
            return field;
        }).toList());
        if (plan.structure != null) {
            var change = plan.structure.change();
            result.put("kind", change.kind().name());
            result.put("placement", change.placement().name());
            if (request.table != null) {
                result.put("table", tableImpact(request.table, change.grid(), !confirming));
            } else if (request.removal) {
                removal(result, change, !confirming);
            }
        }
        if (!confirming) {
            if (request.interaction != null) {
                put(result, "nodeRef", request.nodeRef);
                put(result, "parentRef", request.interaction.dialogRef);
                if (request.interaction.removesButton()) {
                    result.put("fallbackToParent", plan.structure.change().fallback());
                }
            } else if (request.table != null) {
                result.put("nodeRef", ref("node", plan.structure.change().nodeId()));
                result.put("cellRef", request.cellRef);
            } else if (plan.structure != null) {
                result.put("parentRef", ref("node", plan.structure.change().parentId()));
                String owner = plan.structure.change().cellId();
                if (owner != null) {
                    result.put("cellRef", ref("cell", owner));
                }
            } else if (plan.skin == null) {
                result.put(cell ? "cellRef" : "nodeRef", cell ? request.cellRef : request.nodeRef);
            }
            String key = plan.changed() ? allocate.get() : null;
            if (key != null) {
                result.put("previewRef", key);
            }
            bound.accept(result);
            if (key != null) {
                proposal = new Proposal(key, System.nanoTime() + java.time.Duration.ofMinutes(2).toNanos(),
                        dependency, plan, proof);
            }
            return result;
        }

        long previous = history.currentRevision();
        String token = allocate.get();
        // Reserve the reference before committing. verifyOutcome opens an empty generation.
        boolean parent = request.removal || request.interaction != null && request.interaction.removesButton();
        String fresh = plan.structure == null ? null : allocate.get();
        String freshCell = request.removal && plan.structure.change().cellId() != null ? allocate.get() : null;
        if (fresh != null) {
            result.put(parent ? "parentRef" : "nodeRef", fresh);
            put(result, "cellRef", freshCell);
        }
        result.put("undoToken", token);
        result.put("revision", revision + 1);
        result.put("dirty", true);
        bound.accept(result);
        bound.accept(status("undone", revision + 2, false));
        Runnable finalGuard = () -> {
            check.run();
            if (proof != null && !proof.current() || System.nanoTime() - pending.expires >= 0) {
                throw reject.apply("INVALID_PREVIEW");
            }
        };
        if (plan.skin != null) {
            editor.changeSkin(plan.skin, false, finalGuard);
        } else if (plan.structure == null) {
            editor.applyProperties(plan.property, finalGuard);
        } else {
            editor.applyStructure(plan.structure, finalGuard);
        }
        verifyOutcome(editor, tab, request.revision, access);
        if (fresh != null) {
            var change = plan.structure.change();
            publishReference("node/" + (parent ? change.parentId() : change.nodeId()), fresh);
            if (freshCell != null) {
                publishReference("cell/" + change.cellId(), freshCell);
            }
        }
        if (!history.canUndo() || history.previousRevision() != previous || history.currentRevision() == previous) {
            throw reject.apply("OUTCOME_UNKNOWN");
        }
        String currentSkin = plan.skin == null ? initialSkin : plan.skin.after();
        if (!Objects.equals(tab.asset().skinId, currentSkin)) {
            throw reject.apply("OUTCOME_UNKNOWN");
        }
        inverse = new Inverse(token, new Dependency(editor), history.currentRevision(), previous, currentSkin, initialSkin);
        result.put("dirty", history.isDirty());
        return result;
    }

    private HudStructureEdit interaction(Interaction input, String nodeRef, List<HudPropertyEdit.Assignment<?>> fields) {
        String node = nodeRef == null ? null : target("node", nodeRef);
        if (input.dialogRef != null) {
            var op = HudStructureEdit.ResultOperation.valueOf(input.operation.toUpperCase(java.util.Locale.ROOT));
            return new HudStructureEdit.DialogResult(op, target("node", input.dialogRef), node,
                    input.kind, input.resultId, input.close, input.offset, fields);
        }
        String id = target("node", input.targetRef);
        String next = input.replacementRef == null ? id : target("node", input.replacementRef);
        if (input.replacementRef != null && next.equals(id)) {
            throw reject.apply("INVALID_HUD_EDIT");
        }
        return new HudStructureEdit.WindowAction(node, input.operation.equals("add") ? null : id,
                input.operation.equals("remove") ? null : next, input.action);
    }

    private HudStructureEdit.Grid grid(String reference, TableRequest table) {
        String anchor = target("cell", reference);
        String other = table.otherCellRef == null ? null : target("cell", table.otherCellRef);
        if ("move_content".equals(table.operation) || "swap_contents".equals(table.operation)) {
            return new HudStructureEdit.Transfer(anchor, other, "swap_contents".equals(table.operation));
        }
        var action = games.pixscape.studio.service.hud.HudLayoutAuthoring.StructureAction.valueOf(
                table.operation.toUpperCase(java.util.Locale.ROOT));
        return new HudStructureEdit.Table(action, anchor, other, table.logicalColumn);
    }

    private Map<String, Object> tableImpact(TableRequest request, HudStructureEdit.GridImpact grid, boolean previewOnly) {
        var result = new LinkedHashMap<String, Object>();
        result.put("operation", request.operation);
        result.put("rowsBefore", grid.rowsBefore());
        result.put("columnsBefore", grid.columnsBefore());
        result.put("rowsAfter", grid.rowsAfter());
        result.put("columnsAfter", grid.columnsAfter());
        if (!previewOnly) {
            return result;
        }
        var changes = new ArrayList<Map<String, Object>>();
        int boundary = request.logicalColumn;
        boolean rows = grid.rowsBefore() != grid.rowsAfter();
        for (var change : grid.cells()) {
            var effect = new LinkedHashMap<String, Object>();
            if (change.before() != null) {
                effect.put("before", cellState(change.before(), true));
            }
            if (change.after() != null) {
                effect.put("after", cellState(change.after(), change.before() != null));
            }
            if (boundary < 0 && (change.before() == null || change.after() == null)) {
                var position = (change.before() == null ? change.after() : change.before()).position();
                boundary = rows ? position.row() : position.column();
            }
            changes.add(effect);
        }
        result.put("cells", changes);
        int size = rows ? grid.rowsBefore() : grid.columnsBefore();
        int delta = (rows ? grid.rowsAfter() : grid.columnsAfter()) - size;
        int first = boundary + (delta < 0 ? 1 : 0);
        if (delta != 0 && first < size) {
            result.put("shift", Map.of("axis", rows ? "row" : "column", "first", first, "last", size - 1, "delta", delta));
        }
        if (grid.fallback() != null) {
            result.put("fallbackCellRef", ref("cell", grid.fallback().anchor()));
            result.put("fallbackEndRef", ref("cell", grid.fallback().end()));
        }
        return result;
    }

    private Map<String, Object> cellState(HudStructureEdit.CellState state, boolean existing) {
        var result = new LinkedHashMap<String, Object>();
        var p = state.position();
        result.put("row", p.row());
        result.put("cellIndex", p.cellIndex());
        result.put("column", p.column());
        result.put("colspan", p.colspan());
        result.put("constraints", state.constraints());
        result.put("empty", state.contentId() == null);
        if (existing) {
            result.put("cellRef", ref("cell", state.id()));
        }
        if (state.contentId() != null) {
            result.put("contentRef", ref("node", state.contentId()));
        }
        return result;
    }

    private void removal(Map<String, Object> result, HudStructureEdit.Change change, boolean previewOnly) {
        var impact = change.impact();
        result.put("rank", change.rank());
        result.put("fallbackToParent", change.fallback());
        result.put("removedCount", impact.nodes().size());
        result.put("internalCells", impact.internalCells());
        result.put("emptyInternalCells", impact.emptyCells());
        result.put("lostActionCount", impact.actions().size());
        if (previewOnly) {
            result.put("removedNodes", impact.nodes().stream().map(node ->
                    Map.of("nodeRef", ref("node", node.id()), "kind", node.kind().name())).toList());
            result.put("lostActions", impact.actions().stream().map(action ->
                    Map.of("ownerRef", ref("node", action.owner()), "action", action.action().name(),
                            "targetRef", ref("node", action.target()), "index", action.index())).toList());
        }
    }

    private void publishReference(String key, String fresh) {
        refs.put(key, fresh);
        targets.put(fresh, key);
    }

    public Map<String, Object> undo(Undo request, Runnable access) {
        var editor = preview.get();
        var query = new Query("undo", request.hudRef, request.revision, null, null, null, 0, 1);
        var tab = writable(query, editor, access);
        var proof = inverse;
        if (proof == null || !proof.token.equals(request.token) || !proof.dependency.matches(editor)
                || !Objects.equals(tab.asset().skinId, proof.currentSkin)) {
            throw reject.apply("UNDO_CONFLICT");
        }
        inverse = null;
        if (!editor.undoProperties(revision, proof.current, proof.previous,
                guard(query, editor, proof.dependency, access))) {
            throw reject.apply("UNDO_CONFLICT");
        }
        verifyOutcome(editor, tab, request.revision, access);
        if (tab.editSession().currentRevision() != proof.previous || !tab.editSession().canRedo()
                || !Objects.equals(tab.asset().skinId, proof.previousSkin)) {
            throw reject.apply("OUTCOME_UNKNOWN");
        }
        return status("undone", revision, tab.isDirty());
    }

    private void verifyOutcome(HudEditorSession editor, HudScreenEditorDocument tab, long generation, Runnable access) {
        String original = hudRef;
        inverse = null;
        proposal = null;
        try {
            access.run();
            if (preview.get() == editor && verify(new Query("screen", null, 0, null, null, null, 0, 1), editor) == tab
                    && original.equals(hudRef) && revision == generation + 1 && editor.authoringReady(null)
                    && !editor.resourcesStale()) {
                return;
            }
        } catch (RuntimeException uncertain) {
            // The edit may already have reached the native history.
        }
        throw reject.apply("OUTCOME_UNKNOWN");
    }

    public record Capture(String hudRef, long revision, List<String> nodeRefs, List<String> cellRefs) {
        public Capture {
            nodeRefs = List.copyOf(nodeRefs);
            cellRefs = List.copyOf(cellRefs);
            if (nodeRefs.size() + cellRefs.size() > 100 || revision < 0
                    || new HashSet<>(nodeRefs).size() != nodeRefs.size()
                    || new HashSet<>(cellRefs).size() != cellRefs.size()) {
                throw new IllegalArgumentException("Invalid HUD targets.");
            }
        }
    }

    /** Studio-thread identity only. Resizing the same graph does not invalidate this observation. */
    public record Source(HudEditorSession session, MaterializedHud graph, long generation) {}

    public Source captureSource(Capture query, HudAuthoringSession drawn) {
        var session = preview.get();
        verify(new Query("hierarchy", query.hudRef, query.revision, null, null, null, 0, 1), session);
        if (session.isTestMode()) {
            throw reject.apply("HUD_TEST_MODE");
        }
        available(session);
        if (session.hasPreviewGesture() || DragContext.get().peek() != null) {
            throw reject.apply("BUSY");
        }
        if (!session.authoringReady(drawn)) {
            throw reject.apply("VIEWPORT_UNAVAILABLE");
        }
        for (String ref : query.nodeRefs) {
            target("node", ref);
        }
        for (String ref : query.cellRefs) {
            target("cell", ref);
        }
        if (drawn != null && !masked(session)) {
            throw reject.apply("HUD_MASK_UNAVAILABLE");
        }
        return new Source(session, session.materializedHud(), session.resourceGeneration());
    }

    // The pinned Scene2D TextField can fall back to clear text if its mask glyph is absent.
    // Check the actual display sequence, even for image-only requests. Never copy or log the text.
    private static boolean masked(HudEditorSession session) {
        for (var node : session.validation().validatedDocument().nodeIndex().values()) {
            if (node.textField != null && node.textField.passwordMode) {
                var field = session.materializedHud().textField(node.id);
                if (field == null || field.getClass() != TextField.class || !field.isPasswordMode()) {
                    return false;
                }
                try {
                    var display = TextField.class.getDeclaredField("displayText");
                    var mask = TextField.class.getDeclaredField("passwordBuffer");
                    if (!display.trySetAccessible() || !mask.trySetAccessible()) {
                        return false;
                    }
                    var text = (CharSequence) display.get(field);
                    if (text == null || text.length() != field.getText().length()
                            || text.length() > 0 && text != mask.get(field)) {
                        return false;
                    }
                    for (int i = 0; i < text.length(); i++) {
                        if (text.charAt(i) != '\u2022') {
                            return false;
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException unavailable) {
                    return false;
                }
            }
        }
        return true;
    }

    public record Geometry(List<Bounds> nodes, List<Bounds> cells) {}

    public Geometry geometry(Capture query, Source source, HudAuthoringSession drawn) {
        var measure = new HudOverlayGeometry.Drawn(drawn.authoredHost());
        var graph = source.graph;
        return new Geometry(query.nodeRefs.stream()
                .map(ref -> measure.measure(graph.actor(target("node", ref)), null)).toList(),
                query.cellRefs.stream()
                        .map(ref -> measure.measure(null, graph.cell(target("cell", ref)))).toList());
    }

    public Images images(Query q) {
        var session = preview.get();
        verify(q, session);
        available(session);
        return new Images(session.resourceGeneration(), session.imageCandidates());
    }

    private void available(HudEditorSession session) {
        if (session.status() != HudEditorSession.Status.READY || session.resourcesStale()) {
            throw reject.apply("HUD_RESOURCES_UNAVAILABLE");
        }
    }

    public Map<String, Object> read(Query q, Images images) {
        var session = preview.get();
        var tab = verify(q, session);
        var screen = session.inspectScreen();
        var out = new LinkedHashMap<String, Object>();
        out.put("view", q.view);
        out.put("hudRef", hudRef);
        out.put("revision", revision);
        out.put("name", screen.name());
        out.put("dirty", screen.dirty());
        out.put("mode", screen.testMode() ? "test" : "author");
        out.put("status", screen.status().name());
        String resources = screen.resourcesStale() ? "stale"
                : screen.status() == HudEditorSession.Status.READY ? "available" : "unavailable";
        out.put("resources", resources);
        out.put("rootRef", ref("node", screen.rootId()));
        if (q.view.equals("screen")) {
            out.put("open", true);
            out.put("structurallyValid", true);
            out.put("size", "viewport");
            if (screen.skinId() != null) {
                out.put("skinRef", ref("skin", screen.skinId()));
                out.put("skin", logical(screen.skinId()));
            }
            if (screen.atlasId() != null) {
                out.put("atlas", logical(screen.atlasId()));
            }
            if (screen.textureProfileId() != null) {
                out.put("textureProfile", logical(screen.textureProfileId()));
            }
            return out;
        }
        String id = q.nodeRef == null ? null : target("node", q.nodeRef);
        if (q.view.equals("resources")) {
            available(session);
            Node node = id == null ? null : tab.editSession().inspect().node(id);
            options(q, out, session, screen, node, images);
            return out;
        }
        HudInspection model = tab.editSession().inspect();
        switch (q.view) {
            case "node" -> out.put("node", describe(model.node(id), resources));
            case "cell" -> out.put("cell", row(model.cell(target("cell", q.cellRef)), true));
            case "hierarchy" -> {
                List<Row> rows = id == null ? model.hierarchy() : model.subtree(id);
                int end = page(q, out, rows.size());
                out.put("rows", rows.subList(q.offset, end).stream().map(r -> row(r, false)).toList());
            }
            default -> throw reject.apply("INVALID_HUD_QUERY");
        }
        return out;
    }

    private int page(Query q, Map<String, Object> out, int total) {
        if (q.offset != 0 && q.offset >= total) {
            throw reject.apply("RESTART_PAGINATION");
        }
        int end = Math.min(total, q.offset + q.limit);
        out.put("offset", q.offset);
        out.put("limit", q.limit);
        out.put("total", total);
        if (end < total) {
            out.put("nextOffset", end);
        }
        return end;
    }

    private Map<String, Object> row(Row row, boolean detail) {
        var data = new LinkedHashMap<String, Object>();
        data.put("name", row.id());
        data.put("depth", row.depth());
        data.put("rank", row.rank());
        if (row.parentId() != null) {
            data.put("parentRef", ref("node", row.parentId()));
        }
        if (row instanceof Cell c) {
            data.put("record", "cell");
            data.put("cellRef", ref("cell", c.id()));
            data.put("row", c.row());
            data.put("column", c.column());
            data.put("colspan", c.colspan());
            data.put("empty", c.contentId() == null);
            if (c.contentId() != null) {
                data.put("contentRef", ref("node", c.contentId()));
            }
            if (detail) {
                data.put("constraints", c.constraints());
            }
        } else if (row instanceof Node n) {
            data.put("record", "node");
            data.put("nodeRef", ref("node", n.id()));
            data.put("kind", n.kind().name());
            data.put("placement", n.layout().placement().name());
            put(data, "visible", n.layout().visible());
            if (n.cellId() != null) {
                data.put("cellRef", ref("cell", n.cellId()));
            }
        }
        return data;
    }

    private static void put(Map<String, Object> data, String key, Object value) {
        if (value != null) {
            data.put(key, value);
        }
    }

    private Map<String, Object> describe(Node n, String resources) {
        var data = row(n, true);
        data.put("control", n.layout().control().name());
        put(data, "fillParent", n.layout().fillParent());
        put(data, "width", n.layout().width());
        put(data, "height", n.layout().height());
        put(data, "free", n.layout().free());
        put(data, "constraints", n.constraints());
        put(data, "result", n.result());
        put(data, "rows", n.rows());
        put(data, "columns", n.columns());
        put(data, "text", n.text());
        put(data, "typingEnabled", n.typingEnabled());
        put(data, "field", n.field());
        put(data, "choices", n.choices());
        put(data, "checked", n.checked());
        put(data, "disabled", n.disabled());
        put(data, "range", n.range());
        put(data, "clip", n.clip());
        put(data, "scroll", n.scroll());
        put(data, "window", n.window());
        if (n.style() != null) {
            data.put("style", style(n, n.style(), false, resources));
        }
        if (n.tooltip() != null) {
            data.put("tooltip", Map.of("text", n.tooltip().text(),
                    "style", style(n, n.tooltip().style(), true, resources)));
        }
        if (!n.images().isEmpty()) {
            data.put("images", n.images().stream().map(i -> Map.of("state", i.state(),
                    "source", i.source().name(), "name", logical(i.resourceName()),
                    "resourceRef", ref("image", i.resourceName()), "status", resources)).toList());
        }
        if (!n.actions().isEmpty()) {
            data.put("actions", n.actions().stream().map(a -> Map.of("action", a.action().name(),
                    "targetRef", ref("node", a.targetId()))).toList());
        }
        return data;
    }

    private Map<String, Object> style(Node n, HudInspection.Style s, boolean tip, String status) {
        boolean builtin = s.name() == null || s.name().isBlank();
        var data = new LinkedHashMap<String, Object>();
        data.put("name", builtin ? "Default" : s.name());
        data.put("builtin", builtin);
        data.put("status", status);
        data.put("resourceRef", ref("style", styleKey(n, tip, builtin ? null : s.name())));
        if (s.fontAssetId() != null) {
            data.put("fontRef", ref("font", s.fontAssetId().toString()));
            data.put("fontSource", "override");
        } else {
            switch (n.kind()) {
                case SCROLL_PANE, PROGRESS_BAR, SLIDER, IMAGE_BUTTON -> {
                    if (tip) {
                        data.put("fontSource", "style");
                    }
                }
                default -> data.put("fontSource", "style");
            }
        }
        return data;
    }

    private static String styleKey(Node node, boolean tip, String name) {
        return (tip ? "tooltip" : node.kind().name()) + (name == null ? "/builtin" : "/named/" + name);
    }

    private static String logical(String value) {
        return value.substring(Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\')) + 1);
    }

    private void styles(List<Option> options, Node node, HudInspection.Style style, boolean tip, List<String> names) {
        String role = tip ? "tooltip" : "widget";
        options.add(new Option(styleKey(node, tip, null), "Default", role,
                style.name() == null || style.name().isBlank(), true));
        for (String name : names) {
            options.add(new Option(styleKey(node, tip, name), name, role, name.equals(style.name()), false));
        }
    }

    private void options(Query q, Map<String, Object> out, HudEditorSession session,
                         HudEditorSession.Screen screen, Node node, Images images) {
        var options = new ArrayList<Option>();
        switch (q.kind) {
            case "image" -> {
                if (images == null || session.resourceGeneration() != images.generation()) {
                    throw reject.apply("RESTART_PAGINATION");
                }
                for (var image : images.candidates()) {
                    var value = image.option();
                    options.add(new Option(value.resourceName(), value.label(), null, false, false));
                }
            }
            case "skin" -> {
                for (var skin : session.skinResourceOptions()) {
                    options.add(new Option(skin.skinId(), skin.label(), null,
                            skin.skinId().equals(screen.skinId()), false));
                }
            }
            case "font" -> {
                for (var font : session.fontResourceOptions()) {
                    options.add(new Option(font.assetId().toString(), font.label(), null, false, false));
                }
            }
            case "style" -> {
                if (node.style() != null) {
                    styles(options, node, node.style(), false, session.styleNames(node.kind(), node.style()));
                }
                if (node.tooltip() != null) {
                    var style = node.tooltip().style();
                    styles(options, node, style, true, session.textTooltipStyleNames(style.fontAssetId() != null));
                }
            }
            default -> throw reject.apply("INVALID_HUD_QUERY");
        }
        if (options.size() > 65536) {
            throw reject.apply("DATA_LIMIT");
        }
        long generation = session.resourceGeneration();
        if (q.offset != 0 && !new Cursor(q.nodeRef, q.offset, q.limit, generation, options)
                .equals(cursors.get(q.kind))) {
            throw reject.apply("RESTART_PAGINATION");
        }
        int end = page(q, out, options.size());
        var rows = new ArrayList<Map<String, Object>>();
        for (var option : options.subList(q.offset, end)) {
            var data = new LinkedHashMap<String, Object>();
            String resource = ref(q.kind, option.key);
            data.put("resourceRef", resource);
            // A node description alone is not proof of an available project option.
            targets.put(resource, q.kind + "/" + option.key);
            data.put("name", option.name);
            data.put("status", "available");
            put(data, "role", option.role);
            if (option.role != null || q.kind.equals("skin")) {
                data.put("selected", option.selected);
            }
            if (option.role != null) {
                data.put("builtin", option.builtin);
            }
            rows.add(data);
        }
        out.put("kind", q.kind);
        out.put("rows", rows);
        if (end < options.size()) {
            cursors.put(q.kind, new Cursor(q.nodeRef, end, q.limit, generation, List.copyOf(options)));
        } else {
            cursors.remove(q.kind);
        }
    }
}
