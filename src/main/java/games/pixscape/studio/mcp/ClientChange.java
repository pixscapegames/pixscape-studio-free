package games.pixscape.studio.mcp;

import java.nio.file.Path;

/** Preview contains the one proposed entry and a digest, never the existing profile. */
public record ClientChange(ClientLink link, String fingerprint, boolean remove, boolean unchanged, Path executable) {
    public String snippet() {
        return link.block().strip();
    }

    public String preview() {
        if (link.client().equals("other")) {
            return "Create " + (link.persistent() ? "protected" : "session-only") + " access for pixscape?\n\n"
                    + snippet() + "\n\nAny previous generic token will stop working. "
                    + "Copy the new token separately after confirming.";
        }
        var verb = remove ? "Remove" : unchanged ? "Already configured" : "Configure";
        return verb + "  |  User scope  |  " + link.name() + "\n" + link.target()
                + (executable == null ? "\nCLI not found." : "\nCLI: " + executable) + "\n\n"
                + snippet() + "\n\n" + (remove ? "Revoke this access and leave other entries intact."
                : link.persistent() ? "The client will run this local helper to retrieve a protected header. No API key is needed."
                : "Session only. Only a new Codex process started by Studio receives this access.");
    }
}
