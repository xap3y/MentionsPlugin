package eu.xap3y.mentions.manager;

import eu.xap3y.mentions.api.iface.CommandManagerIface;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.incendo.cloud.SenderMapper;
import org.incendo.cloud.annotations.AnnotationParser;
import org.incendo.cloud.bukkit.CloudBukkitCapabilities;
import org.incendo.cloud.execution.ExecutionCoordinator;
import org.incendo.cloud.paper.LegacyPaperCommandManager;
import org.jetbrains.annotations.NotNull;

import java.util.logging.Level;

public class CommandManager implements CommandManagerIface<CommandSender> {

    private final AnnotationParser<CommandSender> parser;

    public CommandManager(JavaPlugin instance) {
        ExecutionCoordinator<CommandSender> coordinator = ExecutionCoordinator.asyncCoordinator();
        LegacyPaperCommandManager<CommandSender> manager = new LegacyPaperCommandManager<CommandSender>(
                instance,
                coordinator,
                SenderMapper.identity()
        );
        if (manager.hasCapability(CloudBukkitCapabilities.NATIVE_BRIGADIER)) {
            // cloud's legacy Brigadier mapper reflects on NMS classes that newer Paper builds no longer have;
            // commands still work through the Bukkit command map without it
            try {
                manager.registerBrigadier();
                manager.brigadierManager().setNativeNumberSuggestions(false);
            } catch (RuntimeException | LinkageError e) {
                instance.getLogger().log(Level.WARNING, "Brigadier support unavailable on this server, continuing without it", e);
            }
        }

        parser = new AnnotationParser<>(manager, CommandSender.class);
    }

    @Override
    public void parse(@NotNull Object... instances) {
        parser.parse(instances);
    }

    @Override
    public AnnotationParser<CommandSender> getParser() {
        return parser;
    }
}