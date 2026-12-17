package com.agentscopea2a.v2.security;

import com.agentscopea2a.v2.skillManager.entity.SkillFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.regex.Pattern;

/** The configured root is trusted. Each child must be a single portable file name. */
public final class StoragePaths {
    private static final Pattern DEVICE = Pattern.compile(
            "(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9]) *(\\..*)?");

    private StoragePaths() {}

    public static boolean validName(String name) {
        return validName(name, 255);
    }

    public static boolean validName(String name, int maxLength) {
        return name != null && !name.isBlank() && name.length() <= maxLength
                && !name.endsWith(".") && !name.endsWith(" ")
                && !DEVICE.matcher(name).matches()
                && name.chars().noneMatch(c -> Character.isISOControl(c) || "/\\:*?\"<>|".indexOf(c) >= 0);
    }

    public static Path child(Path root, String... names) {
        Path base = root.toAbsolutePath().normalize();
        Path path = base;
        for (String name : names) {
            if (!validName(name)) throw new IllegalStateException("FileNameInvalid");
            try {
                path = path.resolve(name).normalize();
                if (!path.startsWith(base)) throw new IllegalStateException("FilePathInvalid");
                var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther() || (!attrs.isDirectory() && !attrs.isRegularFile())) {
                    throw new IllegalStateException("FilePathInvalid");
                }
            } catch (NoSuchFileException missing) {
                // Uploads may create the owner directory and file.
            } catch (IOException | InvalidPathException e) {
                throw new IllegalStateException("FilePathInvalid", e);
            }
        }
        return path;
    }

    public static Path skillFile(String baseDir, SkillFile file) {
        Path root = Path.of(baseDir).toAbsolutePath().normalize();
        Path expected = child(root, file.getUserId(), file.getFilename());
        if (Files.isDirectory(expected)) throw new IllegalStateException("FilePathInvalid");
        String stored = file.getStoragePath();
        if (stored != null) {
            String portable = stored.replace('\\', '/');
            if (portable.equals(file.getUserId() + "/" + file.getFilename())
                    || portable.equals(expected.toString().replace('\\', '/'))) return expected;
        }
        throw new IllegalStateException("FilePathInvalid");
    }
}
