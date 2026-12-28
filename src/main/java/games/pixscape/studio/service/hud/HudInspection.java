package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.document.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One detached preorder of a published document. No preview actors or editable DTOs escape. */
public final class HudInspection {
    public enum Placement {ROOT, FREE, DIRECT, CELL, DIALOG_RESULT}

    public enum Control {VIEWPORT, ANCHORS, PARENT, CELL, DIALOG_BUTTON_TABLE}

    public record Layout(Placement placement, Control control, Float width, Float height,
                         Boolean visible, Boolean fillParent, Free free) {
        public boolean parentSized() {
            return placement != Placement.ROOT && placement != Placement.FREE;
        }
    }

    public record Free(HudHorizontalAnchor horizontalAnchor, HudVerticalAnchor verticalAnchor,
                       float pivotX, float pivotY, float offsetX, float offsetY) {
    }

    public record Constraints(Float minWidth, Float minHeight, Float prefWidth, Float prefHeight,
                              Float maxWidth, Float maxHeight, float padTop, float padRight,
                              float padBottom, float padLeft, boolean fillX, boolean fillY,
                              boolean expandX, boolean expandY, boolean uniformX, boolean uniformY,
                              HudHorizontalAlign horizontalAlign, HudVerticalAlign verticalAlign) {
        static Constraints of(HudCellConstraints c) {
            return new Constraints(c.minWidth, c.minHeight, c.prefWidth, c.prefHeight, c.maxWidth,
                    c.maxHeight, c.padTop, c.padRight, c.padBottom, c.padLeft, c.fillX, c.fillY,
                    c.expandX, c.expandY, c.uniformX, c.uniformY, c.horizontalAlign, c.verticalAlign);
        }
    }

    public record Style(String name, Integer fontAssetId) {
    }

    public record Tooltip(String text, Style style) {
    }

    public record Image(String state, HudImageSource source, String resourceName) {
    }

    public record Field(String messageText, int maxLength, boolean passwordMode) {
    }

    public record Choices(List<String> items, int selectedIndex, Boolean required, Integer maxListCount) {
        public Choices {
            items = List.copyOf(items);
        }
    }

    public record Range(float min, float max, float stepSize, float value, HudSliderOrientation orientation) {
    }

    public record Scroll(boolean scrollingDisabledX, boolean scrollingDisabledY, boolean fadeScrollBars,
                         boolean flickScroll, boolean smoothScrolling, boolean overscrollX, boolean overscrollY) {
    }

    public record Window(String title, boolean movable, boolean resizable, boolean modal, boolean keepWithinStage) {
    }

    public record Action(String targetId, HudWindowActionKind action) {
    }

    public record Result(String resultId, boolean closeAfterActivation) {
    }

    public sealed interface Row permits Node, Cell {
        String id();

        String parentId();

        int depth();

        int rank();
    }

    public record Cell(String id, String parentId, int depth, int rank, int row, int column,
                       int colspan, String contentId, Constraints constraints) implements Row {
    }

    /** Parent is the owning widget. For explicit cells cellId is the intermediate Items entry. */
    public record Node(String id, String parentId, int depth, int rank, HudNodeKind kind, Layout layout,
                       String cellId, Constraints constraints, Result result, Integer rows, Integer columns,
                       Style style, String text, Boolean typingEnabled, Field field, Choices choices,
                       Boolean checked, Boolean disabled, Range range, Boolean clip, Scroll scroll,
                       Window window, Tooltip tooltip, List<Image> images, List<Action> actions) implements Row {
        public Node {
            images = List.copyOf(images);
            actions = List.copyOf(actions);
        }
    }

    private final List<Row> rows = new ArrayList<>();
    private final Map<String, Integer> nodes = new HashMap<>();
    private final Map<String, Cell> cells = new HashMap<>();
    private final Map<String, Integer> ends = new HashMap<>();

    // O(nodes + cells + payload), built once per explicit read. No cross-publication cache.
    HudInspection(HudDocumentV1 document) {
        append(document.root, null, 0, 0, null, null, null);
    }

    public List<Row> hierarchy() {
        return java.util.Collections.unmodifiableList(rows);
    }

    /** O(1) lookup, including misses. */
    public List<Row> subtree(String nodeId) {
        Integer start = nodes.get(nodeId);
        return start == null ? List.of() : hierarchy().subList(start, ends.get(nodeId));
    }

    public Node node(String id) {
        Integer index = nodes.get(id);
        return index == null ? null : (Node) rows.get(index);
    }

    public Cell cell(String id) {
        return cells.get(id);
    }

    private void append(HudNode node, String parent, int depth, int rank, HudChild child,
                        Cell cell, HudDialogResultButton button) {
        if (depth > 128 || rows.size() >= 65536 || nodes.putIfAbsent(node.id, rows.size()) != null) {
            throw new IllegalArgumentException("Invalid or oversized HUD hierarchy.");
        }
        Layout layout = layout(node, child, cell != null, button != null, parent == null, depth == 1);
        Constraints constraints = cell != null ? cell.constraints()
                : child != null && child.cell != null ? Constraints.of(child.cell) : null;
        Result result = button == null ? null : new Result(button.resultId, button.closeAfterActivation);
        rows.add(describe(node, parent, depth, rank, layout, cell, constraints, result));
        int index = 0;
        if (node.dialog != null) {
            for (var entry : node.dialog.resultButtons) {
                append(entry.button, node.id, depth + 1, index++, null, null, entry);
            }
        }
        for (HudChild relation : node.children) {
            append(relation.node, node.id, depth + 1, index++, relation, null, null);
        }
        if (node.table != null) {
            for (int row = 0; row < node.table.rows.size(); row++) {
                HudLayoutAuthoring.visitRow(node, row, (position, authored) -> {
                    Cell value = new Cell(authored.id, node.id, depth + 1, position.cellIndex(),
                            position.row(), position.column(), position.colspan(),
                            authored.content == null ? null : authored.content.id, Constraints.of(authored.constraints));
                    if (rows.size() >= 65536 || cells.putIfAbsent(value.id(), value) != null) {
                        throw new IllegalArgumentException("Invalid or oversized HUD table.");
                    }
                    rows.add(value);
                    if (value.contentId() != null) {
                        append(authored.content, node.id, depth + 2, 0, null, value, null);
                    }
                });
            }
        }
        ends.put(node.id, rows.size());
    }

    public static Layout layout(HudNode node, HudChild relation, boolean inCell, boolean result,
                                boolean root, boolean childOfRoot) {
        Placement placement = result ? Placement.DIALOG_RESULT : inCell ? Placement.CELL
                : relation == null ? Placement.ROOT : switch (relation.placementKind) {
                    case CELL -> Placement.CELL;
                    case FREE -> Placement.FREE;
                    case DIRECT -> Placement.DIRECT;
                };
        Control control = switch (placement) {
            case ROOT -> Control.VIEWPORT;
            case FREE -> Control.ANCHORS;
            case DIRECT -> Control.PARENT;
            case CELL -> Control.CELL;
            case DIALOG_RESULT -> Control.DIALOG_BUTTON_TABLE;
        };
        HudFreePlacement f = relation == null ? null : relation.free;
        Free free = f == null ? null : new Free(f.horizontalAnchor, f.verticalAnchor, f.pivotX, f.pivotY,
                f.offsetX, f.offsetY);
        boolean sized = !root && (placement == Placement.ROOT || placement == Placement.FREE);
        return new Layout(placement, control, sized ? node.actor.width : null, sized ? node.actor.height : null,
                node.kind == HudNodeKind.DIALOG ? null : node.visible,
                node.kind == HudNodeKind.TABLE && relation != null && childOfRoot ? node.fillParent : null, free);
    }

    public static Style style(HudNode n) {
        return switch (n.kind) {
            case LABEL -> new Style(n.label.styleName, n.label.fontAssetId);
            case TEXTRA_LABEL -> new Style(n.textraLabel.styleName, n.textraLabel.fontAssetId);
            case TEXT_BUTTON -> new Style(n.textButton.styleName, n.textButton.fontAssetId);
            case IMAGE_TEXT_BUTTON -> new Style(n.imageTextButton.styleName, n.imageTextButton.fontAssetId);
            case TEXT_FIELD -> new Style(n.textField.styleName, n.textField.fontAssetId);
            case SELECT_BOX -> new Style(n.selectBox.styleName, n.selectBox.fontAssetId);
            case LIST -> new Style(n.list.styleName, n.list.fontAssetId);
            case CHECK_BOX -> new Style(n.checkBox.styleName, n.checkBox.fontAssetId);
            case WINDOW -> new Style(n.window.styleName, n.window.fontAssetId);
            case DIALOG -> new Style(n.dialog.styleName, n.dialog.fontAssetId);
            case IMAGE_BUTTON -> new Style(n.imageButton.styleName, null);
            case SLIDER -> new Style(n.slider.styleName, null);
            case PROGRESS_BAR -> new Style(n.progressBar.styleName, null);
            case SCROLL_PANE -> new Style(n.scrollPane.styleName, null);
            default -> null;
        };
    }

    static String text(HudNode n) {
        return switch (n.kind) {
            case LABEL -> n.label.text;
            case TEXTRA_LABEL -> n.textraLabel.text;
            case TEXT_BUTTON -> n.textButton.text;
            case IMAGE_TEXT_BUTTON -> n.imageTextButton.text;
            case CHECK_BOX -> n.checkBox.text;
            case TEXT_FIELD -> n.textField.passwordMode ? null : n.textField.text;
            default -> null;
        };
    }

    static Boolean disabled(HudNode n) {
        return switch (n.kind) {
            case SELECT_BOX -> n.selectBox.disabled;
            case CHECK_BOX -> n.checkBox.disabled;
            case SLIDER -> n.slider.disabled;
            case PROGRESS_BAR -> n.progressBar.disabled;
            default -> null;
        };
    }

    private static Node describe(HudNode n, String parent, int depth, int rank, Layout layout,
                                 Cell cell, Constraints constraints, Result result) {
        var field = n.textField;
        var list = n.list;
        var box = n.selectBox;
        var slider = n.slider;
        var bar = n.progressBar;
        var scroll = n.scrollPane;
        var tip = n.tooltip;
        HudWindowData window = n.dialog != null ? n.dialog : n.window;
        List<Action> actions = n.windowActions.stream().map(a -> new Action(a.targetId, a.action)).toList();
        return new Node(n.id, parent, depth, rank, n.kind, layout, cell == null ? null : cell.id(),
                constraints, result, n.table == null ? null : n.table.rows.size(),
                n.table == null ? null : n.table.columns, style(n), text(n),
                n.textraLabel == null ? null : n.textraLabel.typingEnabled,
                field == null ? null : new Field(field.messageText, field.maxLength, field.passwordMode),
                list != null ? new Choices(list.items, list.selectedIndex, list.required, null)
                        : box == null ? null : new Choices(box.items, box.selectedIndex, null, box.maxListCount),
                n.checkBox == null ? null : n.checkBox.checked, disabled(n),
                slider != null ? new Range(slider.min, slider.max, slider.stepSize, slider.value, slider.orientation)
                        : bar == null ? null : new Range(bar.min, bar.max, bar.stepSize, bar.value, bar.orientation),
                n.container == null ? null : n.container.clip,
                scroll == null ? null : new Scroll(scroll.scrollingDisabledX, scroll.scrollingDisabledY,
                        scroll.fadeScrollBars, scroll.flickScroll, scroll.smoothScrolling,
                        scroll.overscrollX, scroll.overscrollY),
                window == null ? null : new Window(window.title, window.movable, window.resizable,
                        window.modal, window.keepWithinStage),
                tip == null ? null : new Tooltip(tip.text, new Style(tip.styleName, tip.fontAssetId)),
                images(n), actions);
    }

    public enum ImageButtonImageSlot {
        UP("Image"), DOWN("Down image"), OVER("Over image"), DISABLED("Disabled image"),
        CHECKED("Checked image"), CHECKED_DOWN("Checked down image"),
        CHECKED_OVER("Checked over image");

        private final String label;

        ImageButtonImageSlot(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        public HudImageData get(HudImageButtonData data) {
            return switch (this) {
                case UP -> data.imageUp;
                case DOWN -> data.imageDown;
                case OVER -> data.imageOver;
                case DISABLED -> data.imageDisabled;
                case CHECKED -> data.imageChecked;
                case CHECKED_DOWN -> data.imageCheckedDown;
                case CHECKED_OVER -> data.imageCheckedOver;
            };
        }

        private void set(HudImageButtonData data, HudImageData image) {
            switch (this) {
                case UP -> data.imageUp = image;
                case DOWN -> data.imageDown = image;
                case OVER -> data.imageOver = image;
                case DISABLED -> data.imageDisabled = image;
                case CHECKED -> data.imageChecked = image;
                case CHECKED_DOWN -> data.imageCheckedDown = image;
                case CHECKED_OVER -> data.imageCheckedOver = image;
            }
        }

        public HudImageData get(HudImageTextButtonData data) {
            return switch (this) {
                case UP -> data.imageUp;
                case DOWN -> data.imageDown;
                case OVER -> data.imageOver;
                case DISABLED -> data.imageDisabled;
                case CHECKED -> data.imageChecked;
                case CHECKED_DOWN -> data.imageCheckedDown;
                case CHECKED_OVER -> data.imageCheckedOver;
            };
        }
        public void set(HudNode node, String resource) {
            HudImageData image = null;
            if (resource != null && !resource.isBlank()) {
                image = new HudImageData();
                image.source = HudImageSource.REGION;
                image.resourceName = resource;
            }
            if (node.imageButton != null) {
                set(node.imageButton, image);
            } else {
                set(node.imageTextButton, image);
            }
        }

        private void set(HudImageTextButtonData data, HudImageData image) {
            switch (this) {
                case UP -> data.imageUp = image;
                case DOWN -> data.imageDown = image;
                case OVER -> data.imageOver = image;
                case DISABLED -> data.imageDisabled = image;
                case CHECKED -> data.imageChecked = image;
                case CHECKED_DOWN -> data.imageCheckedDown = image;
                case CHECKED_OVER -> data.imageCheckedOver = image;
            }
        }

        public HudImageData get(HudNode node) {
            return node.imageButton == null ? get(node.imageTextButton) : get(node.imageButton);
        }
    }

    private static List<Image> images(HudNode n) {
        if (n.image != null) {
            return List.of(new Image("IMAGE", n.image.source, n.image.resourceName));
        }
        var a = n.imageButton;
        var b = n.imageTextButton;
        if (a == null && b == null) {
            return List.of();
        }
        List<Image> images = new ArrayList<>();
        for (var slot : ImageButtonImageSlot.values()) {
            add(images, slot.name(), slot.get(n));
        }
        return images;
    }

    private static void add(List<Image> images, String state, HudImageData image) {
        if (image != null) {
            images.add(new Image(state, image.source, image.resourceName));
        }
    }
}
