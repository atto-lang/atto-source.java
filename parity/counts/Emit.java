import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import dev.oreslang.compiler.LinkedScalarGuestC;
class Emit {
    public static void main(String[] args) throws Exception {
        String src = Files.readString(Path.of("parity/counts/add.atto"));
        String entry = "src/main.atto";
        String output = LinkedScalarGuestC.emitFunction(Map.of(entry,src),entry,"evaluate",2);
        Files.writeString(Path.of(args[0]),output);
    }
}
