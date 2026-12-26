package games.pixscape.studio.service.physics;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.Box2dSyncSystem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntUnaryOperator;

/** Cold validation of the removal closure against authored relations, including unflushed additions. */
public record BodyDependencies(List<Joint> joints, Map<Integer, Endpoint> endpoints) {
    public static final int MAX_SLOTS = 65536;
    public static final int MAX_ITEMS = 100;

    static void check(boolean valid, String reason) {
        if (!valid) {
            throw new IllegalStateException(reason);
        }
    }

    public record Joint(int entity, boolean direct, boolean affected, Map<String, Object> values) {
    }

    public record Endpoint(int layer, int type) {
    }

    public int affected() {
        return (int) joints.stream().filter(Joint::affected).count();
    }

    private static final String PENDING = "PHYSICS_NOT_READY";

    static BodyDependencies capture(World world, PhysicsService physics, int owner, int slots, IntUnaryOperator layer) {
        check(slots <= MAX_SLOTS, "DATA_LIMIT");
        var bases = world.getMapper(PhysicsJointComponent.class);
        var gears = world.getMapper(PhysicsGearJointComponent.class);
        var direct = new HashSet<Integer>();
        var affected = new HashSet<Integer>();
        var sync = world.getSystem(Box2dSyncSystem.class);
        var reverse = new HashMap<Integer, Set<Integer>>();
        for (int id = 0; id < slots; id++) {
            var j = bases.getSafe(id, null);
            if (j != null && (j.aEid == owner || j.bEid == owner)) {
                direct.add(id);
                check(direct.size() <= MAX_ITEMS, "DATA_LIMIT");
            }
        }
        affected.addAll(direct);
        for (int id = 0; id < slots; id++) {
            var gear = gears.getSafe(id, null);
            if (gear != null) {
                for (int source : new int[]{gear.joint1Eid, gear.joint2Eid}) {
                    if (direct.contains(source)) {
                        reverse.computeIfAbsent(source, ignored -> new HashSet<>()).add(id);
                        affected.add(id);
                        check(affected.size() <= MAX_ITEMS, "DATA_LIMIT");
                    }
                }
            }
        }
        if (sync != null) {
            var index = sync.jointDependencies();
            verify(index.jointsForBody(owner), direct);
            for (int source : direct) {
                verify(index.gearsForSource(source), reverse.getOrDefault(source, Set.of()));
            }
        }
        var actual = physics.collectJointsAffectedByBodyRemoval(owner, new IntArray());
        verify(actual, affected);
        var visit = new LinkedHashSet<Integer>();
        for (int i = 0; i < actual.size; i++) {
            visit.add(actual.get(i));
        }
        for (int id : affected) {
            var gear = gears.getSafe(id, null);
            if (gear != null) {
                var j = bases.getSafe(id, null);
                check(j != null && j.type == PhysicsJointComponent.TYPE_GEAR && gear.joint1Eid != gear.joint2Eid, PENDING);
                source(world, gear.joint1Eid, j.aEid);
                source(world, gear.joint2Eid, j.bEid);
                visit.add(gear.joint1Eid);
                visit.add(gear.joint2Eid);
            }
        }
        check(visit.size() <= MAX_ITEMS, "DATA_LIMIT");
        var endpoints = new HashMap<Integer, Endpoint>();
        var joints = new ArrayList<Joint>();
        for (int id : visit) {
            var j = bases.getSafe(id, null);
            check(j != null && j.aEid != j.bEid, PENDING);
            if (world.getMapper(EntityIndexComponent.class).has(id)) {
                layer.applyAsInt(id);
            }
            for (int endpoint : new int[]{j.aEid, j.bEid}) {
                var b = world.getMapper(PhysicsBodyComponent.class).getSafe(endpoint, null);
                check(b != null, PENDING);
                endpoints.computeIfAbsent(endpoint, key -> new Endpoint(layer.applyAsInt(key), b.type));
            }
            if (sync != null) {
                var rt = world.getMapper(PhysicsRuntimeJointComponent.class).getSafe(id, null);
                var bodies = world.getMapper(PhysicsRuntimeBodyComponent.class);
                var a = bodies.getSafe(j.aEid, null);
                var b = bodies.getSafe(j.bEid, null);
                check(rt != null && rt.joint != null && a != null && b != null && rt.aGen == a.gen && rt.bGen == b.gen
                        && rt.joint.getBodyA() == a.body && rt.joint.getBodyB() == b.body, PENDING);
            }
            joints.add(new Joint(id, direct.contains(id), affected.contains(id),
                    PhysicsJointState.joint(world, id, Integer.toString(id), 1f, Integer::toString, Integer::toString)));
        }
        check(endpoints.size() <= MAX_ITEMS + 1, "DATA_LIMIT");
        return new BodyDependencies(List.copyOf(joints), Map.copyOf(endpoints));
    }

    private static void source(World world, int id, int mobile) {
        var j = id < 0 ? null : world.getMapper(PhysicsJointComponent.class).getSafe(id, null);
        check(j != null && (j.type == PhysicsJointComponent.TYPE_REVOLUTE
                || j.type == PhysicsJointComponent.TYPE_PRISMATIC) && j.bEid == mobile, PENDING);
    }

    private static void verify(IntArray actual, Set<Integer> expected) {
        check((actual == null ? 0 : actual.size) == expected.size(), PENDING);
        if (actual != null) {
            var seen = new HashSet<Integer>();
            for (int i = 0; i < actual.size; i++) {
                check(seen.add(actual.get(i)) && expected.contains(actual.get(i)), PENDING);
            }
        }
    }
}
