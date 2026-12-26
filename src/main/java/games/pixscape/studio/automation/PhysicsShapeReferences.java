package games.pixscape.studio.automation;

import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.physics.PhysicsShapeData;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Session-local index for one owner's ordered source shapes. Slots only guard against replacement. */
final class PhysicsShapeReferences {
    private record Entry(String ref, int id, int slot, WeakReference<PhysicsShapeData> source) {
        boolean matches(PhysicsShapeData shape) {
            return shape != null && id == shape.physicsShapeId && source.refersTo(shape);
        }
    }

    private final WeakReference<PhysicsShapesComponent> owner;
    private final List<Entry> ordered = new ArrayList<>();
    private final Map<String, Entry> byRef = new HashMap<>();

    PhysicsShapeReferences(PhysicsShapesComponent shapes, Supplier<String> issue) {
        owner = new WeakReference<>(shapes);
        var ids = new HashSet<Integer>();
        for (int i = 0; i < shapes.shapes.size; i++) {
            var shape = shapes.shapes.get(i);
            if (shape == null || shape.physicsShapeId <= 0 || !ids.add(shape.physicsShapeId)) {
                throw new IllegalStateException("Ambiguous source shape identity.");
            }
            var entry = new Entry(issue.get(), shape.physicsShapeId, i, new WeakReference<>(shape));
            ordered.add(entry);
            byRef.put(entry.ref, entry);
        }
    }

    // Only the explicit collection query checks the complete order, including unpublished replacements.
    boolean matches(PhysicsShapesComponent shapes) {
        if (!owner.refersTo(shapes) || ordered.size() != shapes.shapes.size) {
            return false;
        }
        for (var entry : ordered) {
            if (!entry.matches(shapes.shapes.get(entry.slot))) {
                return false;
            }
        }
        return true;
    }

    String reference(int slot) {
        return ordered.get(slot).ref;
    }

    PhysicsShapeData resolve(PhysicsShapesComponent shapes, String ref) {
        var entry = byRef.get(ref);
        if (entry == null || !owner.refersTo(shapes) || ordered.size() != shapes.shapes.size) {
            return null;
        }
        var shape = shapes.shapes.get(entry.slot);
        return entry.matches(shape) ? shape : null;
    }
}
