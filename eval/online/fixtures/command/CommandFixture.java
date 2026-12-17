import java.nio.file.Files;
import java.nio.file.Path;
public final class CommandFixture {
    public static void main(String[] args) throws Exception { Files.writeString(Path.of("command.ok"), "command verified"); }
}
