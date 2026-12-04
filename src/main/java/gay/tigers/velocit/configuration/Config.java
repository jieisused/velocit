package gay.tigers.velocit.configuration;

import com.moandjiezana.toml.Toml;
import com.moandjiezana.toml.TomlWriter;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class Config {
    public final VelocitConfig settings;
    private final Path file;

    public Config(Path directory) throws IOException {
        Files.createDirectories(directory);
        file = directory.resolve("config.toml");
        if (Files.exists(file)) {
            try {
                settings = new Toml().read(file.toFile()).to(VelocitConfig.class);
            } catch (RuntimeException e) {
                throw new IOException("Invalid Velocit TOML configuration");
            }
        } else {
            settings = new VelocitConfig();
            save();
        }
    }

    public void save() throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), "config-", ".toml");
        try {
            Files.writeString(temporary, new TomlWriter().write(settings));
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
