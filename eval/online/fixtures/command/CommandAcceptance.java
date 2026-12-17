import java.nio.file.Files;
import java.nio.file.Path;
public final class CommandAcceptance {
    public static void main(String[] args) throws Exception {
        CommandFixture.main(new String[0]);
        if (!Files.readString(Path.of("command.ok")).equals("command verified")) throw new AssertionError("command artifact mismatch");
        System.out.println("COMPLETE " + args[0]);
    }
}
