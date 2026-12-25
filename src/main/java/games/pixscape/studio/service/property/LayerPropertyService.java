package games.pixscape.studio.service.property;

import com.artemis.World;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.LayerParallaxComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.service.LayerService;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/** Synchronous Studio-thread edits. Prepared commands retain model values and history identities only. */
public final class LayerPropertyService {
    public static final float DEFAULT_FACTOR = 1f;
    public static final float MIN_FACTOR = 0f;
    public static final float MAX_FACTOR = 10f;

    /** Null means omitted. Empty descriptions, false and zero are explicit edits. */
    public record Patch(String name, String description, Boolean visible, Boolean locked,
                        Boolean parallax, Float factorX, Float factorY) {
        public static Patch visibility(boolean value) {
            return new Patch(null, null, value, null, null, null, null);
        }

        public static Patch lock(boolean value) {
            return new Patch(null, null, null, value, null, null, null);
        }
    }

    public record State(String name, String description, boolean visible, boolean locked,
                        boolean parallax, float factorX, float factorY) {
    }

    public enum Result {
        READY, APPLIED, UNCHANGED, INVALID_TARGET, INVALID_NAME, INVALID_FACTOR, PARALLAX_DISABLED, REJECTED
    }

    public final class Preparation {
        private final Result result;
        private final AtomicCommand command;
        private final long revision = history.getMutationRevision();
        private final int binding = attachment.getAsInt();

        private Preparation(Result result) {
            this(result, null);
        }

        private Preparation(Result result, AtomicCommand command) {
            this.result = result;
            this.command = command;
        }

        public Result result() {
            return result;
        }

        public AtomicCommand command() {
            return command;
        }

        public Result execute() {
            if (result != Result.READY) {
                return result;
            }
            if (!available() || binding != attachment.getAsInt()) {
                return Result.INVALID_TARGET;
            }
            if (history.getMutationRevision() != revision) {
                return Result.REJECTED;
            }
            history.execute(command);
            return history.getMutationRevision() != revision ? Result.APPLIED : Result.REJECTED;
        }
    }

    /** A UI binding expires on detachment. History survives switching tabs. */
    public final class Target {
        private final long id;
        private final long scene = generation.getAsLong();
        private final int binding = attachment.getAsInt();

        private Target(long id) {
            this.id = id;
        }

        private boolean current(LayerPropertyService service) {
            return service == LayerPropertyService.this && binding == attachment.getAsInt()
                    && scene == generation.getAsLong();
        }
    }

    private final LayerService layers;
    private final HistoryManager history;
    private final World world;
    private final BooleanSupplier active;
    private final LongSupplier generation;
    private final IntSupplier attachment;
    private final Thread studioThread = Thread.currentThread();

    public LayerPropertyService(LayerService layers, HistoryManager history, BooleanSupplier active,
                                LongSupplier generation, IntSupplier attachment) {
        this.layers = layers;
        this.history = history;
        this.world = layers.getWorld();
        this.active = active;
        this.generation = generation;
        this.attachment = attachment;
    }

    public static boolean acceptsNameCharacter(int c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == ' ';
    }

    public static String normalizedName(String input) {
        if (input == null) {
            return null;
        }
        String name = input.trim();
        return !name.isEmpty() && name.chars().allMatch(LayerPropertyService::acceptsNameCharacter) ? name : null;
    }

    public Target target(int entity) {
        long id = available() ? history.historyIds().historyIdOfEntity(entity) : -1;
        return new Target(entity >= 0 && resolve(id) == entity ? id : -1);
    }

    private boolean available() {
        return Thread.currentThread() == studioThread && active.getAsBoolean();
    }

    private int resolve(long id) {
        if (id <= 0 || !available()) {
            return -1;
        }
        int entity = history.historyIds().entityOfHistoryId(id);
        if (entity < 0 || !world.getEntityManager().isActive(entity) || !layers.isLayerEntity(entity)
                || !world.getMapper(LayerMetaComponent.class).has(entity)
                || TiledEntityRole.of(world, entity) != TiledEntityRole.NONE) {
            return -1;
        }
        int index = world.getMapper(LayerComponent.class).get(entity).layerIndex;
        return layers.getLayerEntity(index) == entity ? entity : -1;
    }

    /** Returns null for a missing, foreign or expired binding. */
    public State read(Target target) {
        if (target == null || !target.current(this)) {
            return null;
        }
        int entity = resolve(target.id);
        return entity < 0 ? null : snapshot(entity);
    }

    private State snapshot(int entity) {
        var meta = world.getMapper(LayerMetaComponent.class).get(entity);
        var visibility = world.getMapper(VisibilityComponent.class).getSafe(entity, null);
        var parallax = world.getMapper(LayerParallaxComponent.class);
        var factors = parallax.has(entity) ? parallax.get(entity) : null;
        return new State(meta.name, meta.description, visibility != null && visibility.visible, meta.locked,
                factors != null, factors == null ? DEFAULT_FACTOR : factors.factorX,
                factors == null ? DEFAULT_FACTOR : factors.factorY);
    }

    public record Transition(State state, Result result) {
    }

    /** Project an edit without resolving a live target or allocating a command. */
    public static Transition project(State before, Patch patch) {
        if (before == null) {
            return new Transition(null, Result.INVALID_TARGET);
        }
        String name = patch.name == null ? before.name : normalizedName(patch.name);
        if (patch.name != null && name == null) {
            return new Transition(null, Result.INVALID_NAME);
        }
        boolean enabled = patch.parallax == null ? before.parallax : patch.parallax;
        if (!enabled && (patch.factorX != null || patch.factorY != null)) {
            return new Transition(null, Result.PARALLAX_DISABLED);
        }
        if (!valid(patch.factorX) || !valid(patch.factorY)) {
            return new Transition(null, Result.INVALID_FACTOR);
        }
        State after = new State(name, patch.description == null ? before.description : patch.description.trim(),
                patch.visible == null ? before.visible : patch.visible,
                patch.locked == null ? before.locked : patch.locked, enabled,
                factor(enabled, patch.factorX, before.factorX), factor(enabled, patch.factorY, before.factorY));
        return new Transition(after, before.equals(after) ? Result.UNCHANGED : Result.READY);
    }

    public Preparation prepare(Target target, Patch patch) {
        State before = read(target);
        var transition = project(before, patch);
        if (transition.result != Result.READY) {
            return new Preparation(transition.result);
        }
        return ready("Edit Layer Properties", List.of(new Edit(0, target, before, transition.state)));
    }

    AtomicCommand.Step projectedEdit(int index, int entity, State before, State after) {
        return new Edit(index, target(entity), before, after);
    }

    private static float factor(boolean enabled, Float requested, float previous) {
        if (!enabled) {
            return DEFAULT_FACTOR;
        }
        return requested == null ? previous : requested;
    }

    private static boolean valid(Float value) {
        return value == null || Float.isFinite(value) && value >= MIN_FACTOR && value <= MAX_FACTOR;
    }

    public Preparation prepareAllVisible(boolean visible) {
        return prepareAll("Set Layer Visibility", Patch.visibility(visible));
    }

    public Preparation prepareAllLocked(boolean locked) {
        return prepareAll("Set Layer Locks", Patch.lock(locked));
    }

    private Preparation prepareAll(String label, Patch patch) {
        if (!available()) {
            return new Preparation(Result.INVALID_TARGET);
        }
        var steps = new ArrayList<Edit>();
        for (int i = 0, count = layers.count(); i < count; i++) {
            Target target = target(layers.getLayerEntity(i));
            State before = read(target);
            if (before == null) {
                return new Preparation(Result.INVALID_TARGET);
            }
            State after = new State(before.name, before.description,
                    patch.visible == null ? before.visible : patch.visible,
                    patch.locked == null ? before.locked : patch.locked,
                    before.parallax, before.factorX, before.factorY);
            if (!before.equals(after)) {
                steps.add(new Edit(i, target, before, after));
            }
        }
        return ready(label, steps);
    }

    private Preparation ready(String label, List<Edit> steps) {
        if (steps.isEmpty()) {
            return new Preparation(Result.UNCHANGED);
        }
        return new Preparation(Result.READY, new AtomicCommand(label, steps, (committed, undo, first) -> { }));
    }

    public Result apply(Target target, Patch patch) {
        return prepare(target, patch).execute();
    }

    private final class Edit implements AtomicCommand.Step, Command {
        private final int index;
        private final long id;
        private final long scene;
        private final State before;
        private final State after;
        private final boolean hadVisibility;

        Edit(int index, Target target, State before, State after) {
            this.index = index;
            id = target.id;
            scene = target.scene;
            this.before = before;
            this.after = after;
            hadVisibility = world.getMapper(VisibilityComponent.class).has(resolve(id));
        }

        @Override
        public int index() {
            return index;
        }

        @Override
        public Command command() {
            return this;
        }

        @Override
        public String label() {
            return "Edit Layer Properties";
        }

        @Override
        public boolean matches(boolean applied) {
            int entity = resolve(id);
            return scene == generation.getAsLong() && entity >= 0
                    && (applied ? after : before).equals(snapshot(entity))
                    && world.getMapper(VisibilityComponent.class).has(entity)
                    == (hadVisibility || applied && before.visible != after.visible);
        }

        @Override
        public boolean repair(boolean applied) {
            if (matches(applied)) {
                return true;
            }
            if (!matches(!applied)) {
                return false;
            }
            // Only reverse values owned by this edit. Do not call failed observers or layer setters.
            int entity = resolve(id);
            var value = applied ? after : before;
            var meta = world.getMapper(LayerMetaComponent.class).get(entity);
            if (!Objects.equals(before.name, after.name)) {
                meta.name = value.name;
            }
            if (!Objects.equals(before.description, after.description)) {
                meta.description = value.description;
            }
            if (before.locked != after.locked) {
                meta.locked = value.locked;
            }
            if (before.visible != after.visible) {
                var visibility = world.getMapper(VisibilityComponent.class);
                if (!applied && !hadVisibility) {
                    visibility.remove(entity);
                } else {
                    visibility.create(entity).visible = value.visible;
                }
            }
            restoreParallax(entity, value);
            return true;
        }

        @Override
        public void redo() {
            write(after);
        }

        @Override
        public void undo() {
            write(before);
        }

        private void write(State value) {
            int entity = resolve(id);
            var meta = world.getMapper(LayerMetaComponent.class).get(entity);
            boolean name = !Objects.equals(before.name, after.name);
            boolean description = !Objects.equals(before.description, after.description);
            boolean visibility = before.visible != after.visible;
            if (name) {
                meta.name = value.name;
                EventFlow.i().publish(new EventFlow.LayerNameChanged(entity, value.name, 0));
            }
            if (description) {
                meta.description = value.description;
            }
            if (visibility) {
                if (value == before && !hadVisibility) {
                    world.getMapper(VisibilityComponent.class).remove(entity);
                } else {
                    layers.setLayerVisible(entity, value.visible);
                }
            }
            if (before.locked != after.locked) {
                layers.setLayerLocked(entity, value.locked);
            }
            boolean parallax = restoreParallax(entity, value);
            if (name || description || visibility || parallax) {
                EventFlow.i().publish(new EventFlow.LayerPropertiesChanged(
                        layers, entity, name, description, visibility, parallax));
            }
        }

        private boolean restoreParallax(int entity, State value) {
            boolean parallax = before.parallax != after.parallax
                    || Float.compare(before.factorX, after.factorX) != 0
                    || Float.compare(before.factorY, after.factorY) != 0;
            if (parallax) {
                var mapper = world.getMapper(LayerParallaxComponent.class);
                if (value.parallax) {
                    var factors = mapper.create(entity);
                    factors.factorX = value.factorX;
                    factors.factorY = value.factorY;
                } else {
                    mapper.remove(entity);
                }
            }
            return parallax;
        }
    }
}
