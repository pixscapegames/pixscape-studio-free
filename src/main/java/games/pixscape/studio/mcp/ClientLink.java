package games.pixscape.studio.mcp;

import java.util.Set;
import java.util.UUID;

/** Non-secret proof of ownership. The managed excerpt is verified before removal. */
record ClientLink(String client, String id, String name, int port, String target, String block,
                  boolean active, boolean persistent, boolean created) {
    ClientLink {
        if (!Set.of("codex", "claude", "other").contains(client) || !id.matches("[0-9a-f]{32}")
                || !name.matches("pixscape(-[0-9]{1,4})?") || port < 1024 || port > 65535
                || target == null || block == null) {
            throw new IllegalArgumentException("Invalid association");
        }
    }

    static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    ClientLink revoked() {
        return new ClientLink(client, id, name, port, target, block, false, persistent, created);
    }

    boolean usable(int currentPort) {
        return active && currentPort == port;
    }
}
