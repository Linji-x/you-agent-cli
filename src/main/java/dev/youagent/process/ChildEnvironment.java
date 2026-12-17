package dev.youagent.process;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Avoid accidental credential inheritance. A local process still has the user's OS permissions. */
public final class ChildEnvironment {
    private static final Set<String> INHERITED = Set.of(
            "PATH", "PATHEXT", "SYSTEMROOT", "WINDIR", "COMSPEC", "SYSTEMDRIVE",
            "TEMP", "TMP", "TMPDIR", "HOME", "USERPROFILE", "LOCALAPPDATA", "APPDATA",
            "JAVA_HOME", "LANG", "LC_ALL", "LC_CTYPE", "TZ", "TERM", "USER", "USERNAME");

    private ChildEnvironment() {}

    public static void restrict(Map<String, String> environment) {
        environment.keySet().removeIf(key -> !INHERITED.contains(key.toUpperCase(Locale.ROOT)));
    }
}
