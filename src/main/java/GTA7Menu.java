import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.jcodec.api.FrameGrab;
import org.jcodec.common.io.NIOUtils;
import org.jcodec.common.model.Picture;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.util.*;

public class GTA7Menu extends JavaPlugin implements Listener {

    private final Map<UUID, MenuSession> menuSessions = new HashMap<>();
    private final Map<UUID, GameSession> gameSessions = new HashMap<>();
    private final Set<UUID> singleplayerUsers = new HashSet<>();

    private Location screenAnchor;
    private Location singleSpawn;
    private Location multiSpawn;
    private int loadingSeconds = 7;

    private final List<Component> menuFrames = new ArrayList<>();
    private final List<Component> loadingFrames = new ArrayList<>();

    private static final int VIDEO_W = 64;
    private static final int VIDEO_H = 36;

    @Override
    public void onEnable() {
        getDataFolder().mkdirs();
        loadData();
        getServer().getPluginManager().registerEvents(this, this);
        registerAuthMeHook();

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            loadVideo(new File(getDataFolder(), "menu.mp4"), menuFrames);
            loadVideo(new File(getDataFolder(), "loading.mp4"), loadingFrames);
            getLogger().info("Видео загружены! Меню: " + menuFrames.size() + " кадров, Загрузка: " + loadingFrames.size() + " кадров.");
        });

        startMainLoop();
    }

    @Override
    public void onDisable() {
        for (MenuSession ms : menuSessions.values()) ms.cleanup();
        for (GameSession gs : gameSessions.values()) gs.cleanup();
        menuSessions.clear();
        gameSessions.clear();
        singleplayerUsers.clear();
    }

    @SuppressWarnings("unchecked")
    private void registerAuthMeHook() {
        Plugin authMe = Bukkit.getPluginManager().getPlugin("AuthMe");
        if (authMe == null || !authMe.isEnabled()) return;
        try {
            Class<? extends Event> loginEventClass = (Class<? extends Event>) Class.forName("fr.xephi.authme.events.LoginEvent");
            Bukkit.getPluginManager().registerEvent(loginEventClass, this, EventPriority.MONITOR, (listener, event) -> {
                try {
                    Player p = (Player) loginEventClass.getMethod("getPlayer").invoke(event);
                    Bukkit.getScheduler().runTaskLater(this, () -> openMenuFor(p), 2L);
                } catch (Exception ignored) {}
            }, this);
            getLogger().info("Интеграция с AuthMe подключена.");
        } catch (Exception ignored) {}
    }

    private void loadVideo(File file, List<Component> target) {
        if (!file.exists()) {
            getLogger().warning("Файл не найден: " + file.getName() + " — загрузите его в plugins/GTA7Menu/");
            return;
        }
        try {
            FrameGrab grab = FrameGrab.createFrameGrab(NIOUtils.readableChannel(file));
            Picture pic;
            int count = 0;
            while ((pic = grab.getNativeFrame()) != null && count < 320) {
                target.add(convertPictureToComponent(pic));
                count++;
            }
        } catch (Exception e) {
            getLogger().severe("Ошибка декодирования " + file.getName() + ": " + e.getMessage());
        }
    }

    private Component convertPictureToComponent(Picture pic) {
        int srcW = pic.getWidth();
        int srcH = pic.getHeight();
        byte[] yPlane = pic.getPlaneData(0);
        byte[] uPlane = pic.getPlaneData(1);
        byte[] vPlane = pic.getPlaneData(2);

        var builder = Component.text();
        for (int y = 0; y < VIDEO_H; y++) {
            int sy = (y * srcH) / VIDEO_H;
            for (int x = 0; x < VIDEO_W; x++) {
                int sx = (x * srcW) / VIDEO_W;
                int Y = (yPlane[sy * srcW + sx] + 128) & 0xFF;
                int U = (uPlane[(sy / 2) * (srcW / 2) + (sx / 2)] + 128) & 0xFF;
                int V = (vPlane[(sy / 2) * (srcW / 2) + (sx / 2)] + 128) & 0xFF;

                int r = clamp((int) (Y + 1.402 * (V - 128)));
                int g = clamp((int) (Y - 0.344136 * (U - 128) - 0.714136 * (V - 128)));
                int b = clamp((int) (Y + 1.772 * (U - 128)));

                builder.append(Component.text("█").color(TextColor.color(r, g, b)));
            }
            if (y < VIDEO_H - 1) builder.append(Component.newline());
        }
        return builder.build();
    }

    private int clamp(int val) {
        return Math.max(0, Math.min(255, val));
    }

    private void startMainLoop() {
        new BukkitRunnable() {
            int tick = 0;

            @Override
            public void run() {
                tick++;

                if (tick % 2 == 0) {
                    for (Iterator<Map.Entry<UUID, MenuSession>> it = menuSessions.entrySet().iterator(); it.hasNext(); ) {
                        Map.Entry<UUID, MenuSession> entry = it.next();
                        Player p = Bukkit.getPlayer(entry.getKey());
                        if (p == null || !p.isOnline()) {
                            entry.getValue().cleanup();
                            it.remove();
                            continue;
                        }
                        MenuSession s = entry.getValue();

                        if (p.getGameMode() == GameMode.SPECTATOR && s.cameraAnchor != null) {
                            if (p.getSpectatorTarget() == null || !p.getSpectatorTarget().equals(s.cameraAnchor)) {
                                p.setSpectatorTarget(s.cameraAnchor);
                            }
                        }

                        List<Component> frames = s.isLoading ? loadingFrames : menuFrames;
                        if (!frames.isEmpty() && s.screen != null) {
                            s.screen.text(frames.get((tick / 2) % frames.size()));
                        } else if (s.screen != null) {
                            s.screen.text(Component.text("GTA VII\nЗагрузите menu.mp4 и loading.mp4 в plugins/GTA7Menu/", NamedTextColor.LIGHT_PURPLE));
                        }

                        if (!s.isLoading) {
                            updateHoverEffect(p, s);
                        } else {
                            s.loadingTicks++;
                            if (s.loadingTicks >= loadingSeconds * 10) {
                                boolean isSingle = s.singleplayer;
                                Location dest = isSingle ? singleSpawn : multiSpawn;
                                s.cleanup();
                                it.remove();
                                enterGTAWorld(p, isSingle, dest);
                            }
                        }
                    }
                }

                for (Iterator<Map.Entry<UUID, GameSession>> it = gameSessions.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<UUID, GameSession> entry = it.next();
                    Player p = Bukkit.getPlayer(entry.getKey());
                    if (p == null || !p.isOnline()) {
                        entry.getValue().cleanup();
                        it.remove();
                        continue;
                    }
                    updateThirdPersonAndMinimap(p, entry.getValue(), tick);
                }
            }
        }.runTaskTimer(this, 1L, 1L);
    }
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        e.joinMessage(null);
        p.getInventory().clear();
        singleplayerUsers.remove(p.getUniqueId());

        for (Player other : Bukkit.getOnlinePlayers()) {
            if (!other.equals(p)) {
                p.hidePlayer(this, other);
                other.hidePlayer(this, p);
            }
        }

        Plugin authMe = Bukkit.getPluginManager().getPlugin("AuthMe");
        if (authMe == null || !authMe.isEnabled()) {
            if (screenAnchor != null) {
                Bukkit.getScheduler().runTaskLater(this, () -> openMenuFor(p), 1L);
            }
        }
    }

    private void openMenuFor(Player p) {
        if (screenAnchor == null) return;
        cleanupAllFor(p);
        singleplayerUsers.remove(p.getUniqueId());

        for (Player other : Bukkit.getOnlinePlayers()) {
            if (!other.equals(p)) {
                p.hidePlayer(this, other);
                other.hidePlayer(this, p);
            }
        }

        p.getInventory().clear();
        p.teleport(screenAnchor);
        p.setInvisible(true);
        p.setGameMode(GameMode.SPECTATOR);

        World w = screenAnchor.getWorld();
        ArmorStand camera = w.spawn(screenAnchor, ArmorStand.class, as -> {
            as.setInvisible(true);
            as.setGravity(false);
            as.setMarker(true);
        });
        p.setSpectatorTarget(camera);

        Vector forward = screenAnchor.getDirection().setY(0).normalize();
        Vector right = forward.clone().crossProduct(new Vector(0, 1, 0)).normalize();

        Location screenLoc = screenAnchor.clone().add(forward.clone().multiply(4.2)).add(0, 1.4, 0);
        screenLoc.setYaw(screenAnchor.getYaw() + 180f);
        screenLoc.setPitch(0f);

        TextDisplay screen = w.spawn(screenLoc, TextDisplay.class, td -> {
            td.setBillboard(Display.Billboard.FIXED);
            td.setBackgroundColor(Color.BLACK);
            td.setLineWidth(2000);
            td.setTransformation(new Transformation(
                    new Vector3f(0, -1.6f, 0),
                    new AxisAngle4f(),
                    new Vector3f(0.45f, 0.45f, 0.45f),
                    new AxisAngle4f()
            ));
        });

        Location btnSingleLoc = screenLoc.clone()
                .add(forward.clone().multiply(-0.35))
                .add(right.clone().multiply(-1.55))
                .add(0, -0.45, 0);

        Location btnMultiLoc = screenLoc.clone()
                .add(forward.clone().multiply(-0.35))
                .add(right.clone().multiply(-1.55))
                .add(0, -1.05, 0);

        TextDisplay btnSingle = spawnButton(btnSingleLoc, "▶ ОДИНОЧНЫЙ РЕЖИМ");
        TextDisplay btnMulti = spawnButton(btnMultiLoc, "🌐 МУЛЬТИПЛЕЕР");

        Interaction hitSingle = spawnHitbox(btnSingleLoc);
        Interaction hitMulti = spawnHitbox(btnMultiLoc);

        menuSessions.put(p.getUniqueId(), new MenuSession(camera, screen, btnSingle, btnMulti, hitSingle, hitMulti));
    }

    private TextDisplay spawnButton(Location loc, String label) {
        TextDisplay td = loc.getWorld().spawn(loc, TextDisplay.class, display -> {
            display.setBillboard(Display.Billboard.FIXED);
            display.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
            display.setInterpolationDuration(3);
            display.setInterpolationDelay(0);
        });
        styleRoundedButton(td, label, false, false);
        return td;
    }

    private void styleRoundedButton(TextDisplay td, String label, boolean hovered, boolean clicked) {
        if (td == null || !td.isValid()) return;
        String formatted;
        float scale;

        if (clicked) {
            formatted = "<gradient:#7c3aed:#9333ea><white><bold>   " + label + "   </bold></white></gradient>";
            scale = 1.32f;
            td.setBackgroundColor(Color.fromARGB(245, 124, 58, 237));
        } else if (hovered) {
            formatted = "<gradient:#8b5cf6:#a855f7><white><bold>   " + label + "   </bold></white></gradient>";
            scale = 1.28f;
            td.setBackgroundColor(Color.fromARGB(235, 139, 92, 246));
        } else {
            formatted = "<color:#1e1b4b><bold>   " + label + "   </bold></color>";
            scale = 1.15f;
            td.setBackgroundColor(Color.fromARGB(245, 250, 250, 255));
        }

        td.text(MiniMessage.miniMessage().deserialize(formatted));
        td.setTransformation(new Transformation(
                new Vector3f(),
                new AxisAngle4f(),
                new Vector3f(scale, scale, scale),
                new AxisAngle4f()
        ));
    }

    private Interaction spawnHitbox(Location loc) {
        return loc.getWorld().spawn(loc, Interaction.class, in -> {
            in.setInteractionWidth(2.4f);
            in.setInteractionHeight(0.45f);
        });
    }

    private void updateHoverEffect(Player p, MenuSession s) {
        RayTraceResult ray = p.getWorld().rayTraceEntities(
                p.getEyeLocation(),
                p.getEyeLocation().getDirection(),
                7.0,
                entity -> entity.equals(s.hitSingle) || entity.equals(s.hitMulti)
        );
        Entity hovered = (ray != null) ? ray.getHitEntity() : null;

        boolean hoverSingle = hovered != null && hovered.equals(s.hitSingle);
        boolean hoverMulti = hovered != null && hovered.equals(s.hitMulti);

        if (hoverSingle != s.wasHoverSingle) {
            s.wasHoverSingle = hoverSingle;
            styleRoundedButton(s.btnSingle, "▶ ОДИНОЧНЫЙ РЕЖИМ", hoverSingle, false);
        }

        if (hoverMulti != s.wasHoverMulti) {
            s.wasHoverMulti = hoverMulti;
            styleRoundedButton(s.btnMulti, "🌐 МУЛЬТИПЛЕЕР", hoverMulti, false);
        }
    }

    @EventHandler
    public void onMenuClick(PlayerInteractEntityEvent e) {
        handleMenuEntityClick(e.getPlayer(), e.getRightClicked());
    }

    @EventHandler
    public void onMenuAttack(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p) {
            e.setCancelled(true);
            handleMenuEntityClick(p, e.getEntity());
        }
    }

    @EventHandler
    public void onPlayerInteract(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        MenuSession s = menuSessions.get(p.getUniqueId());
        if (s != null && !s.isLoading) {
            e.setCancelled(true);
            if (s.wasHoverSingle) {
                styleRoundedButton(s.btnSingle, "▶ ОДИНОЧНЫЙ РЕЖИМ", true, true);
                startLoading(p, s, true);
            } else if (s.wasHoverMulti) {
                styleRoundedButton(s.btnMulti, "🌐 МУЛЬТИПЛЕЕР", true, true);
                startLoading(p, s, false);
            }
        }
    }

    private void handleMenuEntityClick(Player p, Entity clicked) {
        MenuSession s = menuSessions.get(p.getUniqueId());
        if (s == null || s.isLoading) return;

        if (clicked.equals(s.hitSingle)) {
            styleRoundedButton(s.btnSingle, "▶ ОДИНОЧНЫЙ РЕЖИМ", true, true);
            startLoading(p, s, true);
        } else if (clicked.equals(s.hitMulti)) {
            styleRoundedButton(s.btnMulti, "🌐 МУЛЬТИПЛЕЕР", true, true);
            startLoading(p, s, false);
        }
    }

    private void startLoading(Player p, MenuSession s, boolean single) {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            s.isLoading = true;
            s.singleplayer = single;
            s.hideButtons();
        }, 4L);
    }

    private void enterGTAWorld(Player p, boolean isSingle, Location dest) {
        p.setSpectatorTarget(null);
        p.getInventory().clear();
        p.setInvisible(false);
        p.setGameMode(GameMode.ADVENTURE);

        if (dest != null) {
            p.teleport(dest);
        }

        if (isSingle) {
            singleplayerUsers.add(p.getUniqueId());
            for (Player other : Bukkit.getOnlinePlayers()) {
                if (!other.equals(p)) {
                    p.hidePlayer(this, other);
                    other.hidePlayer(this, p);
                }
            }
        } else {
            singleplayerUsers.remove(p.getUniqueId());
            for (Player other : Bukkit.getOnlinePlayers()) {
                if (other.equals(p)) continue;
                if (singleplayerUsers.contains(other.getUniqueId()) || menuSessions.containsKey(other.getUniqueId())) {
                    p.hidePlayer(this, other);
                    other.hidePlayer(this, p);
                } else {
                    p.showPlayer(this, other);
                    other.showPlayer(this, p);
                }
            }
        }

        World w = p.getWorld();
        ArmorStand camRig = w.spawn(p.getLocation(), ArmorStand.class, as -> {
            as.setInvisible(true);
            as.setGravity(false);
            as.setMarker(true);
            as.setTeleportDuration(1);
        });

        TextDisplay minimapDisplay = w.spawn(p.getLocation(), TextDisplay.class, td -> {
            td.setBillboard(Display.Billboard.FIXED);
            td.setBackgroundColor(Color.fromARGB(210, 18, 18, 28));
            td.setLineWidth(1000);
            td.setTeleportDuration(1);
            td.setTransformation(new Transformation(
                    new Vector3f(),
                    new AxisAngle4f(),
                    new Vector3f(0.32f, 0.32f, 0.32f),
                    new AxisAngle4f()
            ));
        });

        GameSession gs = new GameSession(camRig, minimapDisplay);
        gameSessions.put(p.getUniqueId(), gs);
        applyCameraMode(p, gs);
    }
    private void cycleCameraMode(Player p) {
        GameSession gs = gameSessions.get(p.getUniqueId());
        if (gs == null) return;
        gs.cameraMode = (gs.cameraMode + 1) % 4;
        applyCameraMode(p, gs);

        String modeName = switch (gs.cameraMode) {
            case 0 -> "Ближняя (GTA 5)";
            case 1 -> "Средняя";
            case 2 -> "Дальняя";
            default -> "От первого лица";
        };
        p.sendActionBar(MiniMessage.miniMessage().deserialize("<color:#a855f7><bold>Камера: " + modeName + "</bold></color>"));
    }

    private void applyCameraMode(Player p, GameSession gs) {
        if (gs.cameraMode == 3) {
            p.setSpectatorTarget(null);
            p.setGameMode(GameMode.ADVENTURE);
            p.getInventory().clear();
        } else {
            p.setGameMode(GameMode.SPECTATOR);
            if (gs.camRig != null && gs.camRig.isValid()) {
                p.setSpectatorTarget(gs.camRig);
            }
        }
    }

    private void updateThirdPersonAndMinimap(Player p, GameSession gs, int tick) {
        if (gs.camRig == null || !gs.camRig.isValid()) return;

        if (gs.cameraMode != 3 && p.getGameMode() == GameMode.SPECTATOR) {
            Input input = p.getCurrentInput();
            float yaw = p.getLocation().getYaw();
            double rad = Math.toRadians(yaw);
            Vector forward = new Vector(-Math.sin(rad), 0, Math.cos(rad)).normalize();
            Vector right = new Vector(-Math.cos(rad), 0, -Math.sin(rad)).normalize();

            Vector move = new Vector(0, 0, 0);
            if (input.isForward()) move.add(forward);
            if (input.isBackward()) move.subtract(forward);
            if (input.isRight()) move.add(right);
            if (input.isLeft()) move.subtract(right);

            double speed = input.isSprint() ? 0.34 : 0.22;
            if (move.lengthSquared() > 0) {
                move.normalize().multiply(speed);
            }

            Location bodyLoc = gs.bodyLocation != null ? gs.bodyLocation : p.getLocation();
            bodyLoc.setYaw(yaw);
            bodyLoc.setPitch(p.getLocation().getPitch());

            Location nextX = bodyLoc.clone().add(move.getX(), 0, 0);
            if (!nextX.getBlock().getType().isSolid() && !nextX.clone().add(0, 1, 0).getBlock().getType().isSolid()) {
                bodyLoc.setX(nextX.getX());
            }
            Location nextZ = bodyLoc.clone().add(0, 0, move.getZ());
            if (!nextZ.getBlock().getType().isSolid() && !nextZ.clone().add(0, 1, 0).getBlock().getType().isSolid()) {
                bodyLoc.setZ(nextZ.getZ());
            }

            Block below = bodyLoc.clone().add(0, -0.1, 0).getBlock();
            if (below.getType().isSolid()) {
                gs.verticalVelocity = input.isJump() ? 0.42 : 0.0;
            } else {
                gs.verticalVelocity = Math.max(-0.8, gs.verticalVelocity - 0.08);
            }
            Location nextY = bodyLoc.clone().add(0, gs.verticalVelocity, 0);
            if (!nextY.getBlock().getType().isSolid()) {
                bodyLoc.setY(nextY.getY());
            } else {
                gs.verticalVelocity = 0.0;
            }

            gs.bodyLocation = bodyLoc;

            double backDist = switch (gs.cameraMode) {
                case 0 -> 2.4;
                case 1 -> 3.8;
                default -> 5.5;
            };
            double rightOffset = (gs.cameraMode == 0) ? 0.65 : 0.45;
            double upOffset = (gs.cameraMode == 0) ? 1.65 : 2.0;

            Location camLoc = bodyLoc.clone()
                    .subtract(forward.clone().multiply(backDist))
                    .add(right.clone().multiply(rightOffset))
                    .add(0, upOffset, 0);

            RayTraceResult wallCheck = bodyLoc.getWorld().rayTraceBlocks(
                    bodyLoc.clone().add(0, 1.5, 0),
                    camLoc.toVector().subtract(bodyLoc.clone().add(0, 1.5, 0).toVector()).normalize(),
                    backDist
            );
            if (wallCheck != null && wallCheck.getHitPosition() != null) {
                camLoc = wallCheck.getHitPosition().toLocation(bodyLoc.getWorld()).add(forward.clone().multiply(0.3));
            }

            camLoc.setYaw(yaw);
            camLoc.setPitch(p.getLocation().getPitch());
            gs.camRig.teleport(camLoc);
            if (p.getSpectatorTarget() == null || !p.getSpectatorTarget().equals(gs.camRig)) {
                p.setSpectatorTarget(gs.camRig);
            }
        } else {
            gs.bodyLocation = p.getLocation();
        }

        if (tick % 4 == 0 && gs.minimap != null && gs.minimap.isValid()) {
            Location eye = p.getEyeLocation();
            Vector dir = eye.getDirection().normalize();
            Vector rightVec = dir.clone().crossProduct(new Vector(0, 1, 0)).normalize();
            Vector upVec = rightVec.clone().crossProduct(dir).normalize();

            Location mapPos = eye.clone()
                    .add(dir.clone().multiply(1.6))
                    .add(rightVec.clone().multiply(-0.78))
                    .add(upVec.clone().multiply(-0.46));

            mapPos.setYaw(eye.getYaw() + 180f);
            mapPos.setPitch(-eye.getPitch());

            gs.minimap.teleport(mapPos);
            gs.minimap.text(renderRoundedMinimap(gs.bodyLocation != null ? gs.bodyLocation : p.getLocation()));
        }
    }

    private Component renderRoundedMinimap(Location center) {
        int radius = 7;
        var builder = Component.text();
        World w = center.getWorld();
        int cx = center.getBlockX();
        int cz = center.getBlockZ();

        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                double dist = Math.sqrt(dx * dx + dz * dz);
                if (dist > radius + 0.3) {
                    builder.append(Component.text(" "));
                } else if (dist > radius - 0.85) {
                    builder.append(Component.text("█").color(TextColor.color(168, 85, 247)));
                } else if (dx == 0 && dz == 0) {
                    builder.append(Component.text("▲").color(TextColor.color(255, 255, 255)));
                } else {
                    Block top = w.getHighestBlockAt(cx + dx, cz + dz);
                    Material mat = top.getType();
                    TextColor c;
                    if (mat == Material.WATER) {
                        c = TextColor.color(56, 189, 248);
                    } else if (mat.name().contains("CONCRETE") || mat.name().contains("STONE") || mat.name().contains("ASPHALT") || mat.name().contains("GRAY")) {
                        c = TextColor.color(75, 85, 99);
                    } else if (mat.name().contains("GRASS") || mat.name().contains("LEAVES")) {
                        c = TextColor.color(34, 197, 94);
                    } else {
                        c = TextColor.color(156, 163, 175);
                    }
                    builder.append(Component.text("█").color(c));
                }
            }
            if (dz < radius) builder.append(Component.newline());
        }
        return builder.build();
    }
    @EventHandler
    public void onSwapHands(PlayerSwapHandItemsEvent e) {
        e.setCancelled(true);
        if (gameSessions.containsKey(e.getPlayer().getUniqueId())) {
            cycleCameraMode(e.getPlayer());
        }
    }

    @EventHandler
    public void onInventoryOpen(InventoryOpenEvent e) {
        if (e.getPlayer() instanceof Player p && !p.isOp()) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent e) {
        if (e.getWhoClicked() instanceof Player p && !p.isOp()) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDropItem(PlayerDropItemEvent e) {
        e.setCancelled(true);
    }

    @EventHandler
    public void onPickupItem(EntityPickupItemEvent e) {
        if (e.getEntity() instanceof Player) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDismount(EntityDismountEvent e) {
        if (e.getEntity() instanceof Player p && menuSessions.containsKey(p.getUniqueId())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        e.quitMessage(null);
        cleanupAllFor(e.getPlayer());
        singleplayerUsers.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onChat(AsyncChatEvent e) {
        Player sender = e.getPlayer();
        if (singleplayerUsers.contains(sender.getUniqueId())) {
            e.viewers().removeIf(audience -> audience instanceof Player target && !target.equals(sender));
        } else {
            e.viewers().removeIf(audience -> audience instanceof Player target && singleplayerUsers.contains(target.getUniqueId()));
        }
    }

    private void cleanupAllFor(Player p) {
        MenuSession ms = menuSessions.remove(p.getUniqueId());
        if (ms != null) ms.cleanup();
        GameSession gs = gameSessions.remove(p.getUniqueId());
        if (gs != null) gs.cleanup();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;

        if (command.getName().equalsIgnoreCase("cam")) {
            cycleCameraMode(p);
            return true;
        }

        if (!p.isOp()) return true;
        if (args.length == 0) {
            p.sendMessage("§d/gta7 setscreen §7— установить экран меню перед собой");
            p.sendMessage("§d/gta7 setspawn single §7— спавн в мире Одиночной игры");
            p.sendMessage("§d/gta7 setspawn multi §7— спавн в мире Мультиплеера");
            p.sendMessage("§d/gta7 test §7— проверить меню прямо сейчас");
            p.sendMessage("§d/gta7 reload §7— перезагрузить видео");
            return true;
        }
        if (args[0].equalsIgnoreCase("setscreen")) {
            screenAnchor = p.getLocation().clone();
            saveData();
            p.sendMessage("§aТочка экрана установлена! Проверьте командой §d/gta7 test");
        } else if (args[0].equalsIgnoreCase("test")) {
            openMenuFor(p);
        } else if (args[0].equalsIgnoreCase("setspawn") && args.length > 1) {
            if (args[1].equalsIgnoreCase("single")) {
                singleSpawn = p.getLocation().clone();
                saveData();
                p.sendMessage("§aТочка Одиночного режима (" + singleSpawn.getWorld().getName() + ") сохранена!");
            } else if (args[1].equalsIgnoreCase("multi")) {
                multiSpawn = p.getLocation().clone();
                saveData();
                p.sendMessage("§aТочка Мультиплеера (" + multiSpawn.getWorld().getName() + ") сохранена!");
            }
        } else if (args[0].equalsIgnoreCase("reload")) {
            menuFrames.clear();
            loadingFrames.clear();
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                loadVideo(new File(getDataFolder(), "menu.mp4"), menuFrames);
                loadVideo(new File(getDataFolder(), "loading.mp4"), loadingFrames);
                p.sendMessage("§aВидео перезагружены!");
            });
        }
        return true;
    }

    private void saveData() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("screen", screenAnchor);
        cfg.set("single", singleSpawn);
        cfg.set("multi", multiSpawn);
        cfg.set("loadingSeconds", loadingSeconds);
        try {
            cfg.save(new File(getDataFolder(), "data.yml"));
        } catch (IOException ignored) {}
    }

    private void loadData() {
        File f = new File(getDataFolder(), "data.yml");
        if (!f.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(f);
        screenAnchor = cfg.getLocation("screen");
        singleSpawn = cfg.getLocation("single");
        multiSpawn = cfg.getLocation("multi");
        loadingSeconds = cfg.getInt("loadingSeconds", 7);
    }

    private static class MenuSession {
        final ArmorStand cameraAnchor;
        final TextDisplay screen;
        final TextDisplay btnSingle;
        final TextDisplay btnMulti;
        final Interaction hitSingle;
        final Interaction hitMulti;
        boolean isLoading = false;
        boolean singleplayer = false;
        boolean wasHoverSingle = false;
        boolean wasHoverMulti = false;
        int loadingTicks = 0;

        MenuSession(ArmorStand cameraAnchor, TextDisplay screen, TextDisplay btnSingle, TextDisplay btnMulti, Interaction hitSingle, Interaction hitMulti) {
            this.cameraAnchor = cameraAnchor;
            this.screen = screen;
            this.btnSingle = btnSingle;
            this.btnMulti = btnMulti;
            this.hitSingle = hitSingle;
            this.hitMulti = hitMulti;
        }

        void hideButtons() {
            if (btnSingle != null) btnSingle.remove();
            if (btnMulti != null) btnMulti.remove();
            if (hitSingle != null) hitSingle.remove();
            if (hitMulti != null) hitMulti.remove();
        }

        void cleanup() {
            hideButtons();
            if (screen != null) screen.remove();
            if (cameraAnchor != null) cameraAnchor.remove();
        }
    }

    private static class GameSession {
        final ArmorStand camRig;
        final TextDisplay minimap;
        int cameraMode = 0;
        Location bodyLocation;
        double verticalVelocity = 0.0;

        GameSession(ArmorStand camRig, TextDisplay minimap) {
            this.camRig = camRig;
            this.minimap = minimap;
        }

        void cleanup() {
            if (camRig != null) camRig.remove();
            if (minimap != null) minimap.remove();
        }
    }
}
