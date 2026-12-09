package net.lovelace.vesuvio;

import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerInteractEvent;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PlayerInteractEvent#isCancelled() is "useInteractedBlock == DENY", and a click into the air is created with DENY, so
 * ignoreCancelled=true silently drops every air click (firework boosts, eating, drawing a bow). Needs no server.
 */
class EventHandlerContractTest {

    @Test
    void noIgnoreCancelledHandlerTakesPlayerInteractEvent() throws Exception {
        Path classes = Path.of(new File(mainClasses()).toURI());
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(classes.resolve("net/lovelace/vesuvio/listener"))) {
            for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".class"))::iterator) {
                String rel = classes.relativize(file).toString().replace(File.separatorChar, '.');
                Class<?> type = Class.forName(rel.substring(0, rel.length() - ".class".length()));
                for (Method method : type.getDeclaredMethods()) {
                    EventHandler handler = method.getAnnotation(EventHandler.class);
                    if (handler != null && handler.ignoreCancelled() && method.getParameterCount() == 1
                            && method.getParameterTypes()[0] == PlayerInteractEvent.class) {
                        offenders.add(type.getSimpleName() + "#" + method.getName());
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "ignoreCancelled=true on PlayerInteractEvent drops air clicks: " + offenders);
    }

    private static String mainClasses() {
        return net.lovelace.vesuvio.Vesuvio.class.getProtectionDomain().getCodeSource().getLocation().getPath();
    }
}
