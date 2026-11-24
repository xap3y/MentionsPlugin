package eu.xap3y.mentions.panel;

import eu.xap3y.mentions.Mentions;
import eu.xap3y.xalib.panel.PanelIntegration;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.ServicePriority;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class MentionsPanelIntegration implements PanelIntegration {
    private enum Type {
        BOOLEAN, TEXT, TITLE_TICKS, SOUND, VOLUME, PITCH, LINES
    }

    private static final Set<String> ACTIONS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("config.get", "config.save"))
    );
    private static final Pattern SOUND_ID = Pattern.compile("[A-Z][A-Z0-9_]{0,99}");
    private static final Pattern GROUP_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Map<String, Type> SETTINGS = settings();
    private static final Map<String, Type> GROUP_SETTINGS = groupSettings();

    private final Mentions plugin;
    private final Path configFile;

    private MentionsPanelIntegration(Mentions plugin) {
        this.plugin = plugin;
        this.configFile = new File(plugin.getDataFolder(), "config.yml").toPath();
    }

    public static void register(Mentions plugin) {
        plugin.getServer().getServicesManager().register(
                PanelIntegration.class, new MentionsPanelIntegration(plugin), plugin, ServicePriority.Normal
        );
    }

    @Override
    public String namespace() {
        return "mentions";
    }

    @Override
    public Set<String> actions() {
        return ACTIONS;
    }

    @Override
    public Map<String, Object> execute(String action, Map<String, Object> data) throws Exception {
        byte[] original = Files.readAllBytes(configFile);
        String revision = revision(original);
        YamlConfiguration config = new YamlConfiguration();
        config.loadFromString(new String(original, StandardCharsets.UTF_8));
        if ("config.get".equals(action)) {
            return snapshot(config, revision);
        }
        if (!"config.save".equals(action)) {
            throw new IllegalArgumentException("Unknown Mentions action");
        }
        if (!revision.equals(data.get("revision"))) {
            return Collections.singletonMap("conflict", true);
        }

        Map<?, ?> values = asMap(data.get("value"), "value");
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            String path = String.valueOf(entry.getKey());
            if ("group-pings".equals(path)) {
                updateGroups(config, asMap(entry.getValue(), path));
            } else {
                config.set(path, validate(SETTINGS.get(path), entry.getValue(), path));
            }
        }
        byte[] updated = config.saveToString().getBytes(StandardCharsets.UTF_8);
        if (!Arrays.equals(Files.readAllBytes(configFile), original)) {
            return Collections.singletonMap("conflict", true);
        }
        Path backups = configFile.getParent().resolve("panel-backups");
        Files.createDirectories(backups);
        Path backup = backups.resolve("config-" + revision + ".yml");
        if (!Files.exists(backup)) {
            Files.copy(configFile, backup);
        }
        replaceConfig(updated);
        try {
            plugin.applyReloadedConfiguration();
        } catch (RuntimeException failure) {
            replaceConfig(original);
            plugin.applyReloadedConfiguration();
            throw failure;
        }
        byte[] saved = Files.readAllBytes(configFile);
        YamlConfiguration current = new YamlConfiguration();
        current.loadFromString(new String(saved, StandardCharsets.UTF_8));
        return snapshot(current, revision(saved));
    }

    private static Map<String, Object> snapshot(YamlConfiguration config, String revision) {
        Map<String, Object> value = new LinkedHashMap<>();
        for (String key : SETTINGS.keySet()) {
            if (config.isSet(key)) {
                value.put(key, config.get(key));
            }
        }

        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        ConfigurationSection groupConfig = config.getConfigurationSection("group-pings");
        if (groupConfig != null) {
            for (String name : groupConfig.getKeys(false)) {
                ConfigurationSection section = groupConfig.getConfigurationSection(name);
                if (section == null) {
                    continue;
                }
                Map<String, Object> group = new LinkedHashMap<>();
                for (String key : GROUP_SETTINGS.keySet()) {
                    if (section.isSet(key)) {
                        group.put(key, section.get(key));
                    }
                }
                groups.put(name, group);
            }
        }
        value.put("group-pings", groups);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("revision", revision);
        snapshot.put("value", value);
        return snapshot;
    }

    private static void updateGroups(YamlConfiguration config, Map<?, ?> edits) {
        if (edits.size() > 200) {
            throw new IllegalArgumentException("Too many mention groups");
        }
        ConfigurationSection root = config.getConfigurationSection("group-pings");
        if (root == null) {
            root = config.createSection("group-pings");
        }
        // Stage each edit before creating, moving or removing sections.
        Map<String, Map<String, Object>> requested = new LinkedHashMap<>();
        Set<String> sources = new HashSet<>();
        for (Map.Entry<?, ?> item : edits.entrySet()) {
            String name = String.valueOf(item.getKey());
            if (root.isSet(name) && !root.isConfigurationSection(name)) {
                throw new IllegalArgumentException("Group name conflicts with an existing setting: " + name);
            }
            Map<?, ?> edit = asMap(item.getValue(), name);
            Object from = edit.get("source");
            String source = from == null ? name : String.valueOf(from);
            if ((!name.equals(source) || !root.isConfigurationSection(name)) && !GROUP_ID.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid mention group name: " + name);
            }
            if (source.contains(".") || (!source.equals(name) && !root.isConfigurationSection(source)) || !sources.add(source)) {
                throw new IllegalArgumentException("Invalid source group: " + source);
            }
            Map<String, Object> merged = new LinkedHashMap<>();
            ConfigurationSection before = root.getConfigurationSection(source);
            if (before != null) {
                merged.putAll(sectionMap(before));
            }
            for (Map.Entry<?, ?> field : asMap(edit.get("fields"), name + ".fields").entrySet()) {
                String fieldName = String.valueOf(field.getKey());
                String path = "group-pings." + name + "." + fieldName;
                Object value = validate(GROUP_SETTINGS.get(fieldName), field.getValue(), path);
                if (value instanceof String && ((String) value).isEmpty()
                        && Arrays.asList("group", "permission", "ping-sound").contains(fieldName)) {
                    merged.remove(fieldName);
                } else {
                    merged.put(fieldName, value);
                }
            }
            requested.put(name, merged);
        }
        for (String name : new ArrayList<>(root.getKeys(false))) {
            if (root.isConfigurationSection(name)) {
                root.set(name, null);
            }
        }
        for (Map.Entry<String, Map<String, Object>> group : requested.entrySet()) {
            root.createSection(group.getKey(), group.getValue());
        }
    }

    private static Map<String, Object> sectionMap(ConfigurationSection section) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : section.getValues(false).entrySet()) {
            Object value = entry.getValue();
            values.put(entry.getKey(), value instanceof ConfigurationSection
                    ? sectionMap((ConfigurationSection) value) : value);
        }
        return values;
    }

    private static Map<?, ?> asMap(Object value, String path) {
        if (!(value instanceof Map)) {
            throw new IllegalArgumentException("Expected an object at " + path);
        }
        return (Map<?, ?>) value;
    }

    private static Object validate(Type type, Object value, String path) {
        if (type == null) {
            throw new IllegalArgumentException("Unknown setting: " + path);
        }
        switch (type) {
            case BOOLEAN:
                if (value instanceof Boolean) {
                    return value;
                }
                break;
            case TEXT:
                if (value instanceof String && ((String) value).length() <= 8192) {
                    return value;
                }
                break;
            case SOUND:
                if (value instanceof String && ((String) value).length() <= 100) {
                    String sound = (String) value;
                    if (sound.isEmpty() && path.endsWith(".ping-sound")) {
                        return sound;
                    }
                    if (SOUND_ID.matcher(sound).matches()) {
                        return sound;
                    }
                }
                break;
            case LINES:
                if (path.equals("chat.hover.text") && value instanceof String) {
                    return validate(Type.TEXT, value, path);
                }
                if (value instanceof List && ((List<?>) value).size() <= 200) {
                    for (Object item : (List<?>) value) {
                        validate(Type.TEXT, item, path);
                    }
                    return value;
                }
                break;
            case TITLE_TICKS:
            case VOLUME:
            case PITCH:
                if (!(value instanceof Number)) {
                    break;
                }
                double number = ((Number) value).doubleValue();
                if (!Double.isFinite(number)) {
                    break;
                }
                if (type == Type.TITLE_TICKS && number >= 0
                        && number <= Integer.MAX_VALUE && number == (int) number) {
                    return (int) number;
                }
                if ((type == Type.VOLUME && number >= 0 && number <= 1)
                        || (type == Type.PITCH && number >= 0.5 && number <= 2)) {
                    return number;
                }
                break;
        }
        throw new IllegalArgumentException("Invalid value at " + path);
    }

    private void replaceConfig(byte[] content) throws IOException {
        Path temporary = Files.createTempFile(configFile.getParent(), ".panel-mentions-", ".yml");
        try {
            if (Files.getFileStore(temporary).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(configFile));
            }
            Files.write(temporary, content);
            Files.move(temporary, configFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String revision(byte[] content) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
        StringBuilder result = new StringBuilder(64);
        for (byte part : digest) {
            result.append(Character.forDigit((part & 0xf0) >>> 4, 16));
            result.append(Character.forDigit(part & 0x0f, 16));
        }
        return result.toString();
    }

    private static Map<String, Type> settings() {
        Map<String, Type> types = new LinkedHashMap<>();
        put(types, Type.TEXT, "prefix", "mention-prefix", "actionbar.message", "chat.replace",
                "chat.click.suggestion", "title.title", "title.subtitle", "everyone-ping.text", "everyone-ping.replace");
        put(types, Type.BOOLEAN, "gui-enable", "metrics", "version-check.send-console", "version-check.send-ingame-op",
                "multi-mentions", "self-mention", "actionbar.enabled", "sound.enabled", "chat.enabled",
                "chat.click.enabled", "chat.hover.enabled", "title.enabled", "exclusion.enabled", "exclusion.case-sensitive",
                "everyone-ping.enabled", "everyone-ping.require-permisison", "everyone-ping.enable-title",
                "everyone-ping.enable-actionbar");
        put(types, Type.LINES, "chat.hover.text", "exclusion.players");
        put(types, Type.SOUND, "sound.sound", "everyone-ping.ping-sound");
        put(types, Type.VOLUME, "sound.volume");
        put(types, Type.PITCH, "sound.pitch");
        put(types, Type.TITLE_TICKS, "title.fade-in", "title.stay", "title.fade-out");
        return Collections.unmodifiableMap(types);
    }

    private static Map<String, Type> groupSettings() {
        Map<String, Type> types = new LinkedHashMap<>();
        put(types, Type.BOOLEAN, "enabled", "enable-title", "enable-actionbar");
        put(types, Type.TEXT, "text", "replace", "permission", "group");
        put(types, Type.SOUND, "ping-sound");
        return Collections.unmodifiableMap(types);
    }

    private static void put(Map<String, Type> target, Type type, String... paths) {
        for (String path : paths) {
            target.put(path, type);
        }
    }
}
