package school.classboard.teacher;

import java.io.File;
import java.io.IOException;

// 目录均位于应用私有文件系统。进程在两次重命名之间退出时，备份仍是可用模型。
final class AsrModelStore {
    private AsrModelStore() {}

    static File current(File root) {
        File active = new File(root, "asr");
        File backup = new File(root, "asr_backup");
        return !active.exists() && backup.isDirectory() ? backup : active;
    }

    static void install(File root, File staging) throws IOException {
        File active = new File(root, "asr");
        File backup = new File(root, "asr_backup");
        if (active.exists() && (!remove(backup) || !active.renameTo(backup))) {
            throw new IOException("无法备份现有模型。");
        }
        if (!staging.renameTo(active)) {
            if (backup.exists() && !backup.renameTo(active)) {
                throw new IOException("更新失败，继续使用备份模型。");
            }
            throw new IOException("保存模型目录失败。");
        }
        remove(backup);
    }

    static boolean delete(File root) {
        return remove(new File(root, "asr_backup")) && remove(new File(root, "asr"))
                && remove(new File(root, "asr_staging"));
    }

    static boolean remove(File file) {
        if (!file.exists()) return true;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) return false;
            for (File child : children) if (!remove(child)) return false;
        }
        return file.delete();
    }
}
