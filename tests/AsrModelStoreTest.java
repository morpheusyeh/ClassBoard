package school.classboard.teacher;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

public final class AsrModelStoreTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) throws IOException {
        File root = Files.createTempDirectory("classboard-asr-test").toFile();
        File active = new File(root, "asr");
        File staging = new File(root, "asr_staging");
        File backup = new File(root, "asr_backup");
        try {
            check(staging.mkdir() && new File(staging, "old").createNewFile());
            AsrModelStore.install(root, staging);
            try {
                AsrModelStore.install(root, staging);
                throw new AssertionError("Missing staging directory accepted");
            } catch (IOException expected) {
                check(new File(active, "old").isFile());
            }
            check(active.renameTo(backup));
            check(new File(AsrModelStore.current(root), "old").isFile());
            check(staging.mkdir() && new File(staging, "new").createNewFile());
            AsrModelStore.install(root, staging);
            check(new File(active, "new").isFile() && !backup.exists());
            check(backup.mkdir() && staging.mkdir());
            check(AsrModelStore.delete(root) && !active.exists() && !backup.exists() && !staging.exists());
            System.out.println("PASS: install, rollback, interruption recovery, replacement, deletion");
        } finally {
            AsrModelStore.remove(root);
        }
    }
}
