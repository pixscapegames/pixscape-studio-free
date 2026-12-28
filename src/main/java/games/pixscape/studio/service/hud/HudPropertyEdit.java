package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.document.*;
import games.pixscape.studio.ui.config.CommonLayout;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** One explicit target. Assignments retain only immutable authored values. */
public record HudPropertyEdit(String id, boolean cell, List<Assignment<?>> assignments) {
    private enum Scope {
        VISIBLE, TABLE, FREE, TEXT, TYPING, RANGE, DISABLED, CHECK, INPUT, CHOICES, SELECT, LIST, CELL, AUTO, STYLE, FONT, IMAGE,
        WINDOW, SCROLL, TOOLTIP, TOOLTIP_STYLE, TOOLTIP_FONT
    }

    /** Row identity is positional even when two game labels compare equal. */
    public sealed interface Items {
        record Values(List<String> items) implements Items {
            public Values {
                items = List.copyOf(items);
            }
        }

        record Add(int index, String text) implements Items {}
        record Rename(int index, String text) implements Items {}
        record Move(int index, int toIndex) implements Items {}
        record Remove(int index) implements Items {}
    }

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

        public boolean resource() {
            return scope == Scope.STYLE || scope == Scope.FONT || scope == Scope.IMAGE
                    || scope == Scope.TOOLTIP_FONT || scope == Scope.TOOLTIP_STYLE;
        }

        public Assignment<T> set(T value) {
            return new Assignment<>(this, value);
        }
    }

    public record Assignment<T>(Field<T> field, T value) {
        public Assignment {
            if (value == null && field.scope != Scope.AUTO && !field.resource()
                    || value instanceof Float f && !Float.isFinite(f)) {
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
                       long generation, long resources, String fingerprint) {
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
            if (assignments.get(i - 1).field.name.equals(assignments.get(i).field.name)) {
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
                case WINDOW -> node.window != null || node.dialog != null;
                case SCROLL -> node.scrollPane != null;
                case TOOLTIP, TOOLTIP_STYLE, TOOLTIP_FONT -> true;
                case VISIBLE -> layout.visible() != null;
                case TABLE -> layout.fillParent() != null;
                case FREE -> layout.placement() == HudInspection.Placement.FREE;
                case TEXT -> HudInspection.text(node) != null;
                case TYPING -> node.textraLabel != null;
                case RANGE -> node.progressBar != null || node.slider != null;
                case DISABLED -> HudInspection.disabled(node) != null;
                case CHECK -> node.checkBox != null;
                case INPUT -> node.textField != null;
                case SELECT -> node.selectBox != null;
                case LIST -> node.list != null;
                case CHOICES -> node.selectBox != null || node.list != null;
                case STYLE, FONT, IMAGE -> switch (node.kind) {
                    case LABEL, TEXTRA_LABEL, TEXT_BUTTON, IMAGE_BUTTON, IMAGE_TEXT_BUTTON, CHECK_BOX,
                         TEXT_FIELD, SELECT_BOX, LIST, SLIDER, PROGRESS_BAR, WINDOW, DIALOG, SCROLL_PANE -> switch (scope) {
                        case FONT -> HudFontReferences.supports(node.kind);
                        case IMAGE -> node.imageButton != null || node.imageTextButton != null;
                        default -> true;
                    };
                    default -> false;
                };
                default -> false;
            };
        }

        HudWindowData window() {
            return node.window != null ? node.window : node.dialog;
        }

        HudTooltipData tooltip() {
            if (node.tooltip == null) {
                throw new HudEditRejectedException("Tooltip is not enabled.");
            }
            return node.tooltip;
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
            writeText(node, value);
        }

        void disabled(boolean value) {
            switch (node.kind) {
                case PROGRESS_BAR -> node.progressBar.disabled = value;
                case SLIDER -> node.slider.disabled = value;
                case CHECK_BOX -> node.checkBox.disabled = value;
                case SELECT_BOX -> node.selectBox.disabled = value;
                default -> throw new HudEditRejectedException("Expected a control with a disabled state.");
            }
        }

        List<String> items() {
            return node.list == null ? node.selectBox.items : node.list.items;
        }

        int selected() {
            return node.list == null ? node.selectBox.selectedIndex : node.list.selectedIndex;
        }

        void select(int index) {
            if (node.list == null) {
                node.selectBox.selectedIndex = index;
            } else {
                node.list.selectedIndex = index;
            }
        }

        void editItems(Items action) {
            List<String> values = items();
            int index = selected();
            switch (action) {
                case Items.Values initial -> {
                    values.clear();
                    values.addAll(initial.items);
                    index = values.isEmpty() ? -1 : 0;
                }
                case Items.Add add -> {
                    values.add(add.index, add.text);
                    if (index >= add.index) {
                        index++;
                    }
                }
                case Items.Rename rename -> values.set(rename.index, rename.text);
                case Items.Remove remove -> {
                    values.remove(remove.index);
                    if (index > remove.index) {
                        index--;
                    } else if (index == remove.index) {
                        index = Math.min(index, values.size() - 1);
                    }
                }
                case Items.Move move -> {
                    values.add(move.toIndex, values.remove(move.index));
                    if (index == move.index) {
                        index = move.toIndex;
                    } else if (move.index < index && move.toIndex >= index) {
                        index--;
                    } else if (move.index > index && move.toIndex <= index) {
                        index++;
                    }
                }
            }
            if (node.selectBox != null && new java.util.HashSet<>(values).size() != values.size()) {
                throw new HudEditRejectedException("Items must be unique for SelectBox.");
            }
            select(index);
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
        return apply(candidate, false);
    }

    List<Difference> applyResult(HudDocumentV1 candidate) {
        return apply(candidate, true);
    }

    private List<Difference> apply(HudDocumentV1 candidate, boolean dedicatedResult) {
        Target target = resolve(candidate);
        boolean resultButton = !cell && target.layout.placement() == HudInspection.Placement.DIALOG_RESULT;
        boolean transition = false;
        boolean free = false;
        for (var assignment : assignments) {
            var scope = assignment.field.scope;
            boolean payload = scope == Scope.TEXT || scope == Scope.STYLE || scope == Scope.FONT || scope == Scope.IMAGE;
            if (!target.allows(scope) || (dedicatedResult && (!resultButton || !payload))
                    || (resultButton && payload && !dedicatedResult)) {
                throw new HudEditRejectedException("Inapplicable HUD property.");
            }
            if (assignment.field == MODAL && Boolean.TRUE.equals(assignment.value)
                    && target.node.dialog != null && !target.node.dialog.modal
                    && !HudLayoutAuthoring.permitsModalDialog(candidate, target.relation)) {
                throw new HudEditRejectedException("A modal Dialog must be a FREE child of the root Group.");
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
        var originalTip = target.node == null ? null : target.node.tooltip;
        boolean toggleTip = assignments.stream().anyMatch(a -> a.field == TOOLTIP_ENABLED);
        float width = transition ? target.node.actor.width : 0f;
        float height = transition ? target.node.actor.height : 0f;
        boolean choices = target.node != null && target.allows(Scope.CHOICES);
        int original = choices ? target.selected() : -1;
        boolean explicit = false;
        for (var assignment : assignments) {
            if (assignment.field == SELECTED_INDEX) {
                explicit = true;
                target.select((Integer) assignment.value);
            } else {
                result.add(assignment.apply(target));
            }
        }
        if (toggleTip && originalTip != target.node.tooltip) {
            if (originalTip != null) {
                result.add(new Difference("tooltip.text", originalTip.text, null));
                if (originalTip.fontAssetId != null) {
                    result.add(new Difference("tooltip.fontRef", originalTip.fontAssetId, null));
                }
                if (originalTip.styleName != null) {
                    result.add(new Difference("tooltip.removedStyleRef", originalTip.styleName, null));
                }
            } else {
                result.removeIf(d -> d.field.equals(TOOLTIP_TEXT.name));
                result.add(new Difference("tooltip.text", null, target.node.tooltip.text));
            }
        }
        if (choices) {
            boolean required = target.node.list == null || target.node.list.required;
            if (!explicit && required && !target.items().isEmpty() && target.selected() == -1) {
                target.select(0);
            }
            if (target.selected() < -1 || target.selected() >= target.items().size()
                    || required && !target.items().isEmpty() && target.selected() == -1) {
                throw new HudEditRejectedException("Invalid HUD choice selection.");
            }
            if (explicit || original != target.selected()) {
                result.add(new Difference(SELECTED_INDEX.name, original, target.selected()));
            }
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

    static void writeText(HudNode node, String value) {
        switch (node.kind) {
            case LABEL -> node.label.text = value;
            case TEXTRA_LABEL -> node.textraLabel.text = value;
            case TEXT_BUTTON -> node.textButton.text = value;
            case IMAGE_TEXT_BUTTON -> node.imageTextButton.text = value;
            case CHECK_BOX -> node.checkBox.text = value;
            case TEXT_FIELD -> node.textField.text = value;
            default -> throw new HudEditRejectedException("Expected a text control.");
        }
    }

    public static final Field<String> TITLE = new Field<>("title", Scope.WINDOW,
            t -> t.window().title, (t, v) -> t.window().title = v);
    public static final Field<Boolean> MOVABLE = new Field<>("movable", Scope.WINDOW,
            t -> t.window().movable, (t, v) -> t.window().movable = v);
    public static final Field<Boolean> RESIZABLE = new Field<>("resizable", Scope.WINDOW,
            t -> t.window().resizable, (t, v) -> t.window().resizable = v);
    public static final Field<Boolean> MODAL = new Field<>("modal", Scope.WINDOW,
            t -> t.window().modal, (t, v) -> t.window().modal = v);
    public static final Field<Boolean> KEEP_WITHIN_STAGE = new Field<>("keepWithinStage", Scope.WINDOW,
            t -> t.window().keepWithinStage, (t, v) -> t.window().keepWithinStage = v);
    public static final Field<Boolean> SCROLLING_DISABLED_X = new Field<>("scrollingDisabledX", Scope.SCROLL,
            t -> t.node.scrollPane.scrollingDisabledX, (t, v) -> t.node.scrollPane.scrollingDisabledX = v);
    public static final Field<Boolean> SCROLLING_DISABLED_Y = new Field<>("scrollingDisabledY", Scope.SCROLL,
            t -> t.node.scrollPane.scrollingDisabledY, (t, v) -> t.node.scrollPane.scrollingDisabledY = v);
    public static final Field<Boolean> FADE_SCROLL_BARS = new Field<>("fadeScrollBars", Scope.SCROLL,
            t -> t.node.scrollPane.fadeScrollBars, (t, v) -> t.node.scrollPane.fadeScrollBars = v);
    public static final Field<Boolean> FLICK_SCROLL = new Field<>("flickScroll", Scope.SCROLL,
            t -> t.node.scrollPane.flickScroll, (t, v) -> t.node.scrollPane.flickScroll = v);
    public static final Field<Boolean> SMOOTH_SCROLLING = new Field<>("smoothScrolling", Scope.SCROLL,
            t -> t.node.scrollPane.smoothScrolling, (t, v) -> t.node.scrollPane.smoothScrolling = v);
    public static final Field<Boolean> OVERSCROLL_X = new Field<>("overscrollX", Scope.SCROLL,
            t -> t.node.scrollPane.overscrollX, (t, v) -> t.node.scrollPane.overscrollX = v);
    public static final Field<Boolean> OVERSCROLL_Y = new Field<>("overscrollY", Scope.SCROLL,
            t -> t.node.scrollPane.overscrollY, (t, v) -> t.node.scrollPane.overscrollY = v);
    public static final Field<Boolean> TOOLTIP_ENABLED = new Field<>("tooltip.enabled", Scope.TOOLTIP,
            t -> t.node.tooltip != null, (t, v) -> {
                if (v != (t.node.tooltip != null)) {
                    t.node.tooltip = v ? new HudTooltipData() : null;
                }
            });
    public static final Field<String> TOOLTIP_TEXT = new Field<>("tooltip.text", Scope.TOOLTIP,
            t -> t.tooltip().text, (t, v) -> t.tooltip().text = v);
    public static final Field<String> TOOLTIP_STYLE = new Field<>("tooltip.styleRef", Scope.TOOLTIP_STYLE,
            t -> t.tooltip().styleName, (t, v) -> t.tooltip().styleName = v);
    public static final Field<Integer> TOOLTIP_FONT = new Field<>("tooltip.fontRef", Scope.TOOLTIP_FONT,
            t -> t.tooltip().fontAssetId, (t, v) -> t.tooltip().fontAssetId = v);

    public static final Field<String> STYLE = new Field<>("styleRef", Scope.STYLE,
            t -> HudInspection.style(t.node).name(), (t, value) -> {
        switch (t.node.kind) {
            case LABEL -> t.node.label.styleName = value;
            case TEXTRA_LABEL -> t.node.textraLabel.styleName = value;
            case TEXT_BUTTON -> t.node.textButton.styleName = value;
            case IMAGE_BUTTON -> t.node.imageButton.styleName = value;
            case IMAGE_TEXT_BUTTON -> t.node.imageTextButton.styleName = value;
            case TEXT_FIELD -> t.node.textField.styleName = value;
            case SELECT_BOX -> t.node.selectBox.styleName = value;
            case LIST -> t.node.list.styleName = value;
            case CHECK_BOX -> t.node.checkBox.styleName = value;
            case SLIDER -> t.node.slider.styleName = value;
            case WINDOW, DIALOG -> t.window().styleName = value;
            case SCROLL_PANE -> t.node.scrollPane.styleName = value;
            case PROGRESS_BAR -> t.node.progressBar.styleName = value;
            default -> throw new HudEditRejectedException("Unsupported widget style.");
        }
    });
    public static final Field<Integer> FONT = new Field<>("fontRef", Scope.FONT,
            t -> HudFontReferences.assetId(t.node), (t, v) -> HudFontReferences.setAssetId(t.node, v));

    private static final java.util.Map<HudInspection.ImageButtonImageSlot, Field<String>> IMAGES =
            new java.util.EnumMap<>(HudInspection.ImageButtonImageSlot.class);

    static {
        for (var slot : HudInspection.ImageButtonImageSlot.values()) {
            IMAGES.put(slot, new Field<>("images." + slot.name(), Scope.IMAGE, t -> {
                var image = slot.get(t.node);
                return image == null ? null : image.resourceName;
            }, (t, v) -> slot.set(t.node, v)));
        }
    }

    public static Field<String> image(HudInspection.ImageButtonImageSlot slot) {
        return IMAGES.get(slot);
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
            t -> HudInspection.text(t.node), Target::text);
    public static final Field<Boolean> TYPING_ENABLED = new Field<>("typingEnabled", Scope.TYPING,
            t -> t.node.textraLabel.typingEnabled, (t, v) -> t.node.textraLabel.typingEnabled = v);
    public static final Field<Boolean> CHECKED = new Field<>("checked", Scope.CHECK,
            t -> t.node.checkBox.checked, (t, v) -> t.node.checkBox.checked = v);
    public static final Field<String> MESSAGE_TEXT = new Field<>("messageText", Scope.INPUT,
            t -> t.node.textField.messageText, (t, v) -> t.node.textField.messageText = v);
    public static final Field<Integer> MAX_LENGTH = new Field<>("maxLength", Scope.INPUT,
            t -> t.node.textField.maxLength, (t, v) -> t.node.textField.maxLength = v);
    public static final Field<Integer> MAX_LIST_COUNT = new Field<>("maxListCount", Scope.SELECT,
            t -> t.node.selectBox.maxListCount, (t, v) -> t.node.selectBox.maxListCount = v);
    public static final Field<Boolean> REQUIRED = new Field<>("required", Scope.LIST,
            t -> t.node.list.required, (t, v) -> t.node.list.required = v);
    public static final Field<Items> ITEMS = new Field<>("items", Scope.CHOICES,
            t -> new Items.Values(t.items()), Target::editItems);
    public static final Field<Integer> SELECTED_INDEX = new Field<>("selectedIndex", Scope.CHOICES,
            Target::selected, Target::select);
    public static final Field<Boolean> DISABLED = new Field<>("disabled", Scope.DISABLED,
            t -> HudInspection.disabled(t.node), Target::disabled);
    public static final Field<Float> MIN = new Field<>("range.min", Scope.RANGE,
            t -> t.node.slider == null ? t.node.progressBar.min : t.node.slider.min, (t, v) -> {
                if (t.node.slider == null) {
                    t.node.progressBar.min = v;
                } else {
                    t.node.slider.min = v;
                }
            });
    public static final Field<Float> MAX = new Field<>("range.max", Scope.RANGE,
            t -> t.node.slider == null ? t.node.progressBar.max : t.node.slider.max, (t, v) -> {
                if (t.node.slider == null) {
                    t.node.progressBar.max = v;
                } else {
                    t.node.slider.max = v;
                }
            });
    public static final Field<Float> STEP_SIZE = new Field<>("range.stepSize", Scope.RANGE,
            t -> t.node.slider == null ? t.node.progressBar.stepSize : t.node.slider.stepSize, (t, v) -> {
                if (t.node.slider == null) {
                    t.node.progressBar.stepSize = v;
                } else {
                    t.node.slider.stepSize = v;
                }
            });
    public static final Field<Float> VALUE = new Field<>("range.value", Scope.RANGE,
            t -> t.node.slider == null ? t.node.progressBar.value : t.node.slider.value, (t, v) -> {
                if (t.node.slider == null) {
                    t.node.progressBar.value = v;
                } else {
                    t.node.slider.value = v;
                }
            });
    public static final Field<HudSliderOrientation> ORIENTATION = new Field<>("range.orientation", Scope.RANGE,
            t -> t.node.slider == null ? t.node.progressBar.orientation : t.node.slider.orientation, (t, v) -> {
                if (t.node.slider == null) {
                    t.node.progressBar.orientation = v;
                } else {
                    t.node.slider.orientation = v;
                }
            });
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
