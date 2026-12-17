import java.nio.file.Files;
import java.nio.file.Path;
public final class RecoveryAcceptance {
    public static void main(String[] args) throws Exception {
        Broken.main(new String[0]);
        if (!Files.readString(Path.of("recovery.ok")).equals("recovered")) throw new AssertionError("recovery artifact mismatch");
        System.out.println("COMPLETE " + args[0]);
    }
}
