package org.popcraft.chunkyborder;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.popcraft.chunky.Chunky;
import org.popcraft.chunky.event.EventBus;
import org.popcraft.chunky.event.command.ReloadCommandEvent;
import org.popcraft.chunky.platform.Player;
import org.popcraft.chunky.platform.World;
import org.popcraft.chunky.platform.util.Location;
import org.popcraft.chunky.platform.util.Vector2;
import org.popcraft.chunky.platform.util.Vector3;
import org.popcraft.chunky.shape.AbstractEllipse;
import org.popcraft.chunky.shape.AbstractPolygon;
import org.popcraft.chunky.shape.Shape;
import org.popcraft.chunky.shape.ShapeUtil;
import org.popcraft.chunky.util.TranslationKey;
import org.popcraft.chunky.util.Translator;
import org.popcraft.chunky.util.Version;
import org.popcraft.chunkyborder.api.ChunkyBorderAPI;
import org.popcraft.chunkyborder.api.ChunkyBorderAPIImpl;
import org.popcraft.chunkyborder.api.RedirectType;
import org.popcraft.chunkyborder.api.event.border.BorderChangeEvent;
import org.popcraft.chunkyborder.api.event.border.BorderRedirectEvent;
import org.popcraft.chunkyborder.event.server.BlockBreakEvent;
import org.popcraft.chunkyborder.event.server.BlockPlaceEvent;
import org.popcraft.chunkyborder.event.server.CreatureSpawnEvent;
import org.popcraft.chunkyborder.event.server.PlayerQuitEvent;
import org.popcraft.chunkyborder.event.server.PlayerTeleportEvent;
import org.popcraft.chunkyborder.event.server.WorldLoadEvent;
import org.popcraft.chunkyborder.event.server.WorldUnloadEvent;
import org.popcraft.chunkyborder.integration.MapIntegration;
import org.popcraft.chunkyborder.platform.Config;
import org.popcraft.chunkyborder.platform.MapIntegrationLoader;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.popcraft.chunky.util.Translator.translate;

public class ChunkyBorder {
    private static final Logger LOGGER = LogManager.getLogger(ChunkyBorder.class.getSimpleName());
    private final Chunky chunky;
    private final Config config;
    private final MapIntegrationLoader mapIntegrationLoader;
    private final List<MapIntegration> mapIntegrations = new ArrayList<>();
    private final Map<String, BorderData> borders;
    private final Map<UUID, PlayerData> players = new ConcurrentHashMap<>();
    private final Version version, targetVersion;
    private final ChunkyBorderAPI api;

    public ChunkyBorder(final Chunky chunky, final Config config, final MapIntegrationLoader mapIntegrationLoader) {
        this.chunky = chunky;
        this.config = config;
        this.mapIntegrationLoader = mapIntegrationLoader;
        this.borders = loadBorders();
        this.version = loadVersion();
        this.targetVersion = loadTargetVersion();
        this.api = new ChunkyBorderAPIImpl(this);
        subscribeEvents();
        ChunkyBorderProvider.register(this);
    }

    public void disable() {
        final List<MapIntegration> maps = getMapIntegrations();
        maps.forEach(MapIntegration::removeAllShapeMarkers);
        maps.clear();
        saveBorders();
        ChunkyBorderProvider.unregister();
    }

    private void subscribeEvents() {
        final EventBus eventBus = chunky.getEventBus();
        eventBus.subscribe(ReloadCommandEvent.class, e -> {
            getConfig().reload();
            reloadBorders();
            Translator.addCustomTranslation("custom_border_message", config.message());
        });
        eventBus.subscribe(PlayerTeleportEvent.class, e -> {
            final Optional<BorderData> borderData = getBorder(e.getLocation().getWorld().getName());
            e.redirect(borderData.map(BorderData::getBorder)
                    .filter(border -> !border.isBounding(e.getLocation().getX(), e.getLocation().getZ()))
                    .filter(border -> !e.getPlayer().hasPermission("chunkyborder.bypass.move"))
                    .filter(border -> !this.getPlayerData(e.getPlayer().getUUID()).isBypassing())
                    .map(border -> {
                        final Vector2 center = Vector2.of(borderData.get().getCenterX(), borderData.get().getCenterZ());
                        final World world = e.getLocation().getWorld();
                        final Vector3 locationVector = e.getLocation().toVector();
                        final Vector2 to = Vector2.of(locationVector.getX(), locationVector.getZ());
                        final List<Vector2> intersections = new ArrayList<>();
                        if (border instanceof final AbstractPolygon polygon) {
                            final List<Vector2> points = polygon.points();
                            final int size = points.size();
                            for (int i = 0; i < size; ++i) {
                                final Vector2 p1 = points.get(i);
                                final Vector2 p2 = points.get(i == size - 1 ? 0 : i + 1);
                                ShapeUtil.intersection(center.getX(), center.getZ(), to.getX(), to.getZ(), p1.getX(), p1.getZ(), p2.getX(), p2.getZ()).ifPresent(intersections::add);
                            }
                        } else if (border instanceof final AbstractEllipse ellipse) {
                            final Vector2 radii = ellipse.radii();
                            final double angle = Math.atan2(to.getZ() - center.getX(), to.getX() - center.getZ());
                            intersections.add(ShapeUtil.pointOnEllipse(center.getX(), center.getZ(), radii.getX(), radii.getZ(), angle));
                        }
                        if (intersections.isEmpty()) {
                            return world.getSpawn();
                        }
                        final Vector3 centerDirection = new Vector3(center.getX() - to.getX(), 0, center.getZ() - to.getZ()).normalize().multiply(3);
                        Vector2 closest = intersections.get(0);
                        double shortestDistance = Double.MAX_VALUE;
                        for (final Vector2 intersection : intersections) {
                            final double distance = to.distanceSquared(intersection);
                            if (distance < shortestDistance && border.isBounding(intersection.getX() + centerDirection.getX(), intersection.getZ() + centerDirection.getZ())) {
                                closest = intersection;
                                shortestDistance = distance;
                            }
                        }
                        if (shortestDistance == Double.MAX_VALUE) {
                            return world.getSpawn();
                        }
                        final Location insideBorder = new Location(world, closest.getX(), 0, closest.getZ());
                        insideBorder.add(centerDirection);
                        insideBorder.setDirection(centerDirection);
                        final int elevation = world.getElevation((int) insideBorder.getX(), (int) insideBorder.getZ());
                        if (elevation >= world.getMaxElevation()) {
                            return world.getSpawn();
                        }
                        insideBorder.setY(elevation);
                        final Player player = e.getPlayer();
                        if (config.hasMessage()) {
                            if (config.useActionBar()) {
                                player.sendActionBar("custom_border_message");
                            } else {
                                player.sendMessage("custom_border_message");
                            }
                        }
                        getPlayerData(player.getUUID()).setLastLocation(insideBorder);
                        if (!e.isPrevented()) {
                            callRedirectEvent(player, e.getLocation(), insideBorder, e.getType());
                        }
                        return insideBorder;
                    })
                    .orElse(null));
        });
        eventBus.subscribe(WorldLoadEvent.class, e -> {
            migrateBorder(e.world());
            getBorder(e.world().getName())
                    .map(BorderData::getBorder)
                    .ifPresent(border -> mapIntegrations.forEach(mapIntegration -> mapIntegration.addShapeMarker(e.world(), border)));
        });
        eventBus.subscribe(WorldUnloadEvent.class, e -> getBorder(e.world().getName())
                .map(BorderData::getBorder)
                .ifPresent(border -> mapIntegrations.forEach(mapIntegration -> mapIntegration.removeShapeMarker(e.world()))));
        eventBus.subscribe(CreatureSpawnEvent.class, e -> e.setCancelled(getBorder(e.getLocation().getWorld().getName())
                .map(BorderData::getBorder)
                .map(border -> !border.isBounding(e.getLocation().getX(), e.getLocation().getZ()))
                .orElse(false)));
        eventBus.subscribe(BlockPlaceEvent.class, e -> {
            final Location location = e.getLocation();
            e.setCancelled(getBorder(location.getWorld().getName())
                    .map(BorderData::getBorder)
                    .map(border -> {
                        final double x = ((int) location.getX()) + 0.5;
                        final double z = ((int) location.getZ()) + 0.5;
                        return !border.isBounding(x, z) && !e.getPlayer().hasPermission("chunkyborder.bypass.place");
                    })
                    .orElse(false));
        });
        eventBus.subscribe(BlockBreakEvent.class, e -> {
            final Location location = e.getLocation();
            e.setCancelled(getBorder(location.getWorld().getName())
                    .map(BorderData::getBorder)
                    .map(border -> {
                        final double x = ((int) location.getX()) + 0.5;
                        final double z = ((int) location.getZ()) + 0.5;
                        return !border.isBounding(x, z) && !e.getPlayer().hasPermission("chunkyborder.bypass.break");
                    })
                    .orElse(false));
        });
        eventBus.subscribe(PlayerQuitEvent.class, e -> players.remove(e.player().getUUID()));
    }

    public boolean hasCompatibleChunkyVersion() {
        final Version currentVersion = chunky.getVersion();
        final Version requiredVersion = getTargetVersion();
        return currentVersion.isValid() && requiredVersion.isValid() && currentVersion.isHigherThanOrEqualTo(requiredVersion);
    }

    private Version loadVersion() {
        try (final InputStream input = getClass().getClassLoader().getResourceAsStream("version.properties")) {
            final Properties properties = new Properties();
            properties.load(input);
            return new Version(properties.getProperty("version"));
        } catch (IOException e) {
            return Version.INVALID;
        }
    }

    private Version loadTargetVersion() {
        try (final InputStream input = getClass().getClassLoader().getResourceAsStream("version.properties")) {
            final Properties properties = new Properties();
            properties.load(input);
            return new Version(properties.getProperty("target"));
        } catch (IOException e) {
            return Version.INVALID;
        }
    }

    public Chunky getChunky() {
        return chunky;
    }

    public Config getConfig() {
        return config;
    }

    public MapIntegrationLoader getMapIntegrationLoader() {
        return mapIntegrationLoader;
    }

    public List<MapIntegration> getMapIntegrations() {
        return mapIntegrations;
    }

    public Optional<BorderData> getBorder(final String world) {
        final BorderData borderData = borders.get(world);
        if (borderData != null) {
            return Optional.of(borderData);
        }
        return chunky.getServer().getWorld(world).map(implWorld -> borders.get(implWorld.getName()));
    }

    private void migrateBorder(final World world) {
        final String name = world.getName();
        if (borders.containsKey(name)) {
            return;
        }
        for (final String key : borders.keySet()) {
            final Optional<World> borderWorld = chunky.getServer().getWorld(key);
            if (borderWorld.isPresent() && borderWorld.get().getName().equals(name)) {
                final BorderData borderData = borders.remove(key);
                borderData.setWorld(name);
                borders.put(name, borderData);
                return;
            }
        }
    }

    public void addBorder(final World world, final BorderData borderData) {
        final BorderData currentBorder = borders.get(world.getName());
        if (currentBorder != null) {
            borderData.setWrap(currentBorder.getWrap());
        }
        borders.put(world.getName(), borderData);
        final Shape border = borderData.getBorder();
        mapIntegrations.forEach(mapIntegration -> mapIntegration.addShapeMarker(world, border));
        saveBorders();
        chunky.getEventBus().call(new BorderChangeEvent(world.getName(), borderData.toApi()));
    }

    public boolean removeBorder(final World world) {
        if (borders.remove(world.getName()) == null) {
            return false;
        }
        mapIntegrations.forEach(mapIntegration -> mapIntegration.removeShapeMarker(world));
        saveBorders();
        chunky.getEventBus().call(new BorderChangeEvent(world.getName(), null));
        return true;
    }

    public void setWrap(final BorderData borderData, final BorderWrapType wrap) {
        borderData.setWrap(wrap.toString());
        saveBorders();
        chunky.getEventBus().call(new BorderChangeEvent(borderData.getWorld(), borderData.toApi()));
    }

    public void callRedirectEvent(final Player player, final Location from, final Location to, final RedirectType type) {
        chunky.getEventBus().call(new BorderRedirectEvent(player.getUUID(), to.getWorld().getName(), from.getX(), from.getY(), from.getZ(), to.getX(), to.getY(), to.getZ(), type));
    }

    public Map<String, BorderData> getBorders() {
        return borders;
    }

    public Map<UUID, PlayerData> getPlayers() {
        return players;
    }

    public PlayerData getPlayerData(final UUID uuid) {
        return this.players.computeIfAbsent(uuid, x -> new PlayerData(uuid));
    }

    public Version getVersion() {
        return version;
    }

    public Version getTargetVersion() {
        return targetVersion;
    }

    public ChunkyBorderAPI getApi() {
        return api;
    }

    public Map<String, BorderData> loadBorders() {
        try (final FileReader fileReader = new FileReader(new File(config.getDirectory().toFile(), "borders.json"))) {
            final Map<String, BorderData> loadedBorders = new Gson().fromJson(fileReader, new TypeToken<Map<String, BorderData>>() {
            }.getType());
            if (loadedBorders != null) {
                return loadedBorders;
            }
        } catch (IOException | JsonParseException e) {
            LOGGER.warn(() -> translate(TranslationKey.BORDER_LOAD_FAILED));
        }
        return new HashMap<>();
    }

    public void saveBorders() {
        if (borders == null) {
            return;
        }
        try (final FileWriter fileWriter = new FileWriter(new File(config.getDirectory().toFile(), "borders.json"))) {
            fileWriter.write(new GsonBuilder().setPrettyPrinting().create().toJson(borders));
        } catch (IOException e) {
            LOGGER.warn(() -> translate(TranslationKey.BORDER_SAVE_FAILED));
        }
    }

    public void addBorders() {
        chunky.getServer().getWorlds().forEach(this::migrateBorder);
        for (final BorderData borderData : borders.values()) {
            final String worldName = borderData.getWorld();
            if (worldName == null) {
                continue;
            }
            final World world = chunky.getServer().getWorld(worldName).orElse(null);
            if (world == null) {
                continue;
            }
            final Shape border = borderData.getBorder();
            mapIntegrations.forEach(mapIntegration -> mapIntegration.addShapeMarker(world, border));
            chunky.getEventBus().call(new BorderChangeEvent(world.getName(), borderData.toApi()));
        }
    }

    public void reloadBorders() {
        borders.clear();
        borders.putAll(loadBorders());
        addBorders();
    }

    public Logger getLogger() {
        return LOGGER;
    }
}
