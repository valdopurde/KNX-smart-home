package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.util.AtomicJsonFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safe JSON persistence for application automation toggles ({@code knx-settings.json}).
 */
public final class SettingsStore {

    private static final Logger LOG = Logger.getLogger(SettingsStore.class.getName());

    private final Path file;
    private final boolean enabled;
    private final ReentrantLock fileLock = new ReentrantLock();
    private boolean co2AutoEnabled = false;
    private boolean fireplaceAutoEnabled = true;
    private boolean hydrated = false;

    public SettingsStore(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled && file != null;
    }

    public boolean loadCo2AutoEnabled() {
        if (!enabled || !Files.exists(file)) {
            return false;
        }
        fileLock.lock();
        try {
            return hydrateLocked() && co2AutoEnabled;
        } finally {
            fileLock.unlock();
        }
    }

    public void saveCo2AutoEnabled(boolean nextEnabled) {
        if (!enabled) {
            return;
        }
        fileLock.lock();
        try {
            if (!hydrateLocked()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist CO2 auto setting because existing settings file " + file + " could not be read"));
            }
            boolean prev = this.co2AutoEnabled;
            this.co2AutoEnabled = nextEnabled;
            try {
                writeLocked();
            } catch (RuntimeException ex) {
                this.co2AutoEnabled = prev;
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    public boolean loadFireplaceAutoEnabled() {
        if (!enabled || !Files.exists(file)) {
            return true;
        }
        fileLock.lock();
        try {
            return !hydrateLocked() || fireplaceAutoEnabled;
        } finally {
            fileLock.unlock();
        }
    }

    public void saveFireplaceAutoEnabled(boolean nextEnabled) {
        if (!enabled) {
            return;
        }
        fileLock.lock();
        try {
            if (!hydrateLocked()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist Automatic Fireplace mode setting because existing settings file "
                                + file + " could not be read"));
            }
            boolean prev = this.fireplaceAutoEnabled;
            this.fireplaceAutoEnabled = nextEnabled;
            try {
                writeLocked();
            } catch (RuntimeException ex) {
                this.fireplaceAutoEnabled = prev;
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    private boolean hydrateLocked() {
        if (hydrated) {
            return true;
        }
        if (!Files.exists(file)) {
            hydrated = true;
            return true;
        }
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (!content.isEmpty()) {
                Map<String, Object> root = Json.parseObject(content);
                this.co2AutoEnabled = Boolean.TRUE.equals(Json.asBoolean(root.get("co2AutoEnabled")));
                Boolean fp = Json.asBoolean(root.get("fireplaceAutoEnabled"));
                this.fireplaceAutoEnabled = fp != null ? fp : true;
            }
            hydrated = true;
            return true;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not load settings from " + file + ": " + ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "Settings file " + file + " is corrupt ("
                    + ex.getMessage() + "); backing up before rewrite");
            AtomicJsonFile.backupCorruptFileQuietly(file);
            hydrated = true;
            return true;
        }
    }

    private void writeLocked() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("savedAt", Instant.now().toString());
        if (co2AutoEnabled) {
            root.put("co2AutoEnabled", true);
        }
        if (!fireplaceAutoEnabled) {
            root.put("fireplaceAutoEnabled", false);
        }
        try {
            AtomicJsonFile.write(file, Json.stringify(root));
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not persist settings to " + file + ": " + ex.getMessage());
            throw new UncheckedIOException("Could not persist settings to " + file, ex);
        }
    }
}
