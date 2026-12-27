package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.document.*;
import games.pixscape.studio.ui.config.CommonLayout;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** One target, a closed set of scalar assignments, and no references to live UI objects. */
public record HudPropertyEdit(String id, boolean cell, List<Assignment<?>> assignments) {
    private enum Scope { VISIBLE, TABLE, FREE, TEXT, TYPING, BAR, CELL, AUTO }

    public static final class Field<T> {
        private final String name;
        private final Scope scope;
        private final Function<Target, T> read;
        private final BiConsumer<Target, T> write;

        private Field(String name, Scope scope, Function<Target, T> read, BiConsumer<Target, T> write) {
            this.name = name;
            this.scope = scope;
            this.read = read;
            this.write = write;
        }

        public String name() {
            return name;
        }

        public Assignment<T> set(T value) {
            return new Assignment<>(this, value);
        }
    }

    public record Assignment<T>(Field<T> field, T value) {
        public Assignment {
            if (value == null && field.scope != Scope.AUTO || value instanceof Float f && !Float.isFinite(f)) {
                throw new HudEditRejectedException("Invalid HUD property value.");
            }
        }

        private Difference apply(Target target) {
            T before = field.read.apply(target);
            field.write.accept(target, value);
            return new Difference(field.name, before, field.read.apply(target));
        }
    }

    public record Difference(String field, Object before, Object after) {
        public boolean changed() {
            return !Objects.equals(before, after);
        }
    }

    public record Plan(HudPropertyEdit edit, List<Difference> values, boolean changed,
                       long generation, long resources) {
        public Plan {
            values = List.copyOf(values);
        }
    }

    public HudPropertyEdit {
        if (id == null || id.isBlank() || assignments.isEmpty()) {
            throw new HudEditRejectedException("A HUD target and assignments are required.");
        }
        assignments = assignments.stream().sorted(Comparator.comparing(a -> a.field.name)).toList();
        for (int i = 1; i < assignments.size(); i++) {
            if (assignments.get(i - 1).field == assignments.get(i).field) {
                throw new HudEditRejectedException("Duplicate HUD property.");
            }
        }
    }

    public static HudPropertyEdit node(String id, Assignment<?>... patch) {
        return new HudPropertyEdit(id, false, List.of(patch));
    }

    public static HudPropertyEdit cell(String id, Assignment<?>... patch) {
        return new HudPropertyEdit(id, true, List.of(patch));
    }

    private record Target(HudNode node, HudChild relation, HudInspection.Layout layout, HudTableCell cell) {
        boolean allows(Scope scope) {
            if (cell != null) {
                return scope == Scope.CELL || scope == Scope.AUTO;
            }
            return switch (scope) {
                case VISIBLE -> layout.visible() != null;
                case TABLE -> layout.fillParent() != null;
                case FREE -> layout.placement() == HudInspection.Placement.FREE;
                case TEXT -> node.label != null || node.textraLabel != null;
                case TYPING -> node.textraLabel != null;
                case BAR -> node.progressBar != null;
                default -> false;
            };
        }

        void fill(boolean value) {
            if (node.fillParent == value) {
                return;
            }
            node.fillParent = value;
            relation.placementKind = value ? HudPlacementKind.DIRECT : HudPlacementKind.FREE;
            relation.free = value ? null : new HudFreePlacement();
            node.actor.width = value ? 0f : CommonLayout.DEFAULT_FREE_WIDTH;
            node.actor.height = value ? 0f : CommonLayout.DEFAULT_FREE_HEIGHT;
        }

        void text(String value) {
            if (node.label != null) {
                node.label.text = value;
            } else {
                node.textraLabel.text = value;
            }
        }
    }

    private Target resolve(HudDocumentV1 doc) {
        if (cell) {
            var found = HudLayoutAuthoring.cell(doc, id);
            if (found != null) {
                return new Target(null, null, null, found);
            }
        } else {
            var node = HudLayoutAuthoring.node(doc, id);
            if (node != null) {
                var relation = HudLayoutAuthoring.childRelation(doc, id);
                var layout = HudInspection.layout(node, relation,
                        HudLayoutAuthoring.containingCell(doc, id) != null,
                        HudLayoutAuthoring.resultButtonOwner(doc, id) != null,
                        node == doc.root, relation != null && doc.root.children.contains(relation));
                return new Target(node, relation, layout, null);
            }
        }
        throw new HudEditRejectedException("HUD target unavailable.");
    }

    List<Difference> apply(HudDocumentV1 candidate) {
        Target target = resolve(candidate);
        boolean transition = false;
        boolean free = false;
        for (var assignment : assignments) {
            if (!target.allows(assignment.field.scope)) {
                throw new HudEditRejectedException("Inapplicable HUD property.");
            }
            free |= assignment.field.scope == Scope.FREE;
            if (assignment.field == FILL_PARENT) {
                transition = !assignment.value.equals(target.node.fillParent);
            }
        }
        if (transition && free) {
            throw new HudEditRejectedException("Change placement separately from FREE properties.");
        }
        var result = new ArrayList<Difference>();
        float width = transition ? target.node.actor.width : 0f;
        float height = transition ? target.node.actor.height : 0f;
        for (var assignment : assignments) {
            result.add(assignment.apply(target));
        }
        if (transition) {
            var after = resolve(candidate).layout;
            result.add(new Difference("placement", target.layout.placement(), after.placement()));
            result.add(new Difference("free", target.layout.free(), after.free()));
            result.add(new Difference("width", width, target.node.actor.width));
            result.add(new Difference("height", height, target.node.actor.height));
        }
        return result;
    }

    public static final Field<Boolean> VISIBLE = new Field<>("visible", Scope.VISIBLE,
            t -> t.node.visible, (t, v) -> t.node.visible = v);
    public static final Field<Boolean> FILL_PARENT = new Field<>("fillParent", Scope.TABLE,
            t -> t.node.fillParent, Target::fill);
    public static final Field<Float> WIDTH = new Field<>("width", Scope.FREE,
            t -> t.node.actor.width, (t, v) -> t.node.actor.width = v);
    public static final Field<Float> HEIGHT = new Field<>("height", Scope.FREE,
            t -> t.node.actor.height, (t, v) -> t.node.actor.height = v);
    public static final Field<HudHorizontalAnchor> HORIZONTAL_ANCHOR = new Field<>("free.horizontalAnchor", Scope.FREE,
            t -> t.relation.free.horizontalAnchor, (t, v) -> t.relation.free.horizontalAnchor = v);
    public static final Field<HudVerticalAnchor> VERTICAL_ANCHOR = new Field<>("free.verticalAnchor", Scope.FREE,
            t -> t.relation.free.verticalAnchor, (t, v) -> t.relation.free.verticalAnchor = v);
    public static final Field<Float> PIVOT_X = new Field<>("free.pivotX", Scope.FREE,
            t -> t.relation.free.pivotX, (t, v) -> t.relation.free.pivotX = v);
    public static final Field<Float> PIVOT_Y = new Field<>("free.pivotY", Scope.FREE,
            t -> t.relation.free.pivotY, (t, v) -> t.relation.free.pivotY = v);
    public static final Field<Float> OFFSET_X = new Field<>("free.offsetX", Scope.FREE,
            t -> t.relation.free.offsetX, (t, v) -> t.relation.free.offsetX = v);
    public static final Field<Float> OFFSET_Y = new Field<>("free.offsetY", Scope.FREE,
            t -> t.relation.free.offsetY, (t, v) -> t.relation.free.offsetY = v);
    public static final Field<String> TEXT = new Field<>("text", Scope.TEXT,
            t -> t.node.label != null ? t.node.label.text : t.node.textraLabel.text, Target::text);
    public static final Field<Boolean> TYPING_ENABLED = new Field<>("typingEnabled", Scope.TYPING,
            t -> t.node.textraLabel.typingEnabled, (t, v) -> t.node.textraLabel.typingEnabled = v);
    public static final Field<Boolean> DISABLED = new Field<>("disabled", Scope.BAR,
            t -> t.node.progressBar.disabled, (t, v) -> t.node.progressBar.disabled = v);
    public static final Field<Float> MIN = new Field<>("range.min", Scope.BAR,
            t -> t.node.progressBar.min, (t, v) -> t.node.progressBar.min = v);
    public static final Field<Float> MAX = new Field<>("range.max", Scope.BAR,
            t -> t.node.progressBar.max, (t, v) -> t.node.progressBar.max = v);
    public static final Field<Float> STEP_SIZE = new Field<>("range.stepSize", Scope.BAR,
            t -> t.node.progressBar.stepSize, (t, v) -> t.node.progressBar.stepSize = v);
    public static final Field<Float> VALUE = new Field<>("range.value", Scope.BAR,
            t -> t.node.progressBar.value, (t, v) -> t.node.progressBar.value = v);
    public static final Field<HudSliderOrientation> ORIENTATION = new Field<>("range.orientation", Scope.BAR,
            t -> t.node.progressBar.orientation, (t, v) -> t.node.progressBar.orientation = v);
    public static final Field<Float> MIN_WIDTH = new Field<>("constraints.minWidth", Scope.AUTO,
            t -> t.cell.constraints.minWidth, (t, v) -> t.cell.constraints.minWidth = v);
    public static final Field<Float> MIN_HEIGHT = new Field<>("constraints.minHeight", Scope.AUTO,
            t -> t.cell.constraints.minHeight, (t, v) -> t.cell.constraints.minHeight = v);
    public static final Field<Float> PREF_WIDTH = new Field<>("constraints.prefWidth", Scope.AUTO,
            t -> t.cell.constraints.prefWidth, (t, v) -> t.cell.constraints.prefWidth = v);
    public static final Field<Float> PREF_HEIGHT = new Field<>("constraints.prefHeight", Scope.AUTO,
            t -> t.cell.constraints.prefHeight, (t, v) -> t.cell.constraints.prefHeight = v);
    public static final Field<Float> MAX_WIDTH = new Field<>("constraints.maxWidth", Scope.AUTO,
            t -> t.cell.constraints.maxWidth, (t, v) -> t.cell.constraints.maxWidth = v);
    public static final Field<Float> MAX_HEIGHT = new Field<>("constraints.maxHeight", Scope.AUTO,
            t -> t.cell.constraints.maxHeight, (t, v) -> t.cell.constraints.maxHeight = v);
    public static final Field<Float> PAD_LEFT = new Field<>("constraints.padLeft", Scope.CELL,
            t -> t.cell.constraints.padLeft, (t, v) -> t.cell.constraints.padLeft = v);
    public static final Field<Float> PAD_RIGHT = new Field<>("constraints.padRight", Scope.CELL,
            t -> t.cell.constraints.padRight, (t, v) -> t.cell.constraints.padRight = v);
    public static final Field<Float> PAD_TOP = new Field<>("constraints.padTop", Scope.CELL,
            t -> t.cell.constraints.padTop, (t, v) -> t.cell.constraints.padTop = v);
    public static final Field<Float> PAD_BOTTOM = new Field<>("constraints.padBottom", Scope.CELL,
            t -> t.cell.constraints.padBottom, (t, v) -> t.cell.constraints.padBottom = v);
    public static final Field<Boolean> FILL_X = new Field<>("constraints.fillX", Scope.CELL,
            t -> t.cell.constraints.fillX, (t, v) -> t.cell.constraints.fillX = v);
    public static final Field<Boolean> FILL_Y = new Field<>("constraints.fillY", Scope.CELL,
            t -> t.cell.constraints.fillY, (t, v) -> t.cell.constraints.fillY = v);
    public static final Field<Boolean> EXPAND_X = new Field<>("constraints.expandX", Scope.CELL,
            t -> t.cell.constraints.expandX, (t, v) -> t.cell.constraints.expandX = v);
    public static final Field<Boolean> EXPAND_Y = new Field<>("constraints.expandY", Scope.CELL,
            t -> t.cell.constraints.expandY, (t, v) -> t.cell.constraints.expandY = v);
    public static final Field<Boolean> UNIFORM_X = new Field<>("constraints.uniformX", Scope.CELL,
            t -> t.cell.constraints.uniformX, (t, v) -> t.cell.constraints.uniformX = v);
    public static final Field<Boolean> UNIFORM_Y = new Field<>("constraints.uniformY", Scope.CELL,
            t -> t.cell.constraints.uniformY, (t, v) -> t.cell.constraints.uniformY = v);
    public static final Field<HudHorizontalAlign> HORIZONTAL_ALIGN = new Field<>("constraints.horizontalAlign", Scope.CELL,
            t -> t.cell.constraints.horizontalAlign, (t, v) -> t.cell.constraints.horizontalAlign = v);
    public static final Field<HudVerticalAlign> VERTICAL_ALIGN = new Field<>("constraints.verticalAlign", Scope.CELL,
            t -> t.cell.constraints.verticalAlign, (t, v) -> t.cell.constraints.verticalAlign = v);
}
