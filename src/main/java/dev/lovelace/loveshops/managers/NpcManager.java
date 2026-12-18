package dev.lovelace.loveshops.managers;

import dev.lovelace.loveshops.LoveShops;
import dev.lovelace.lovecore.api.npc.NpcHandle;
import dev.lovelace.lovecore.api.npc.NpcSpec;
import dev.lovelace.loveshops.models.NpcData;
import dev.lovelace.loveshops.npc.NpcBridge;
import dev.lovelace.loveshops.npc.NpcKeys;
import dev.lovelace.loveshops.npc.NpcLookup;
import dev.lovelace.loveshops.npc.NpcTags;
import dev.lovelace.loveshops.npc.NpcText;
import dev.lovelace.loveshops.npc.NpcNames;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.persistence.PersistentDataType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

public class NpcManager {

    private final LoveShops plugin;
    private final NamespacedKey npcKey;
    private final Map<UUID, NpcData> loadedNpcs = new ConcurrentHashMap<>();
    private final Map<UUID, Entity> spawnedEntities = new ConcurrentHashMap<>();
    /** Provider key of the NPC LoveShops currently tracks for a row (found, bound or created by us). */
    private final Map<UUID, String> trackedKeys = new ConcurrentHashMap<>();
    /** NPCs re-tagged from their DB row during the current spawnAllNpcs pass (legacy-tag fallback). */
    private int retagged;
    private final Set<UUID> missingBindings = ConcurrentHashMap.newKeySet();
    private final Set<UUID> rebinding = ConcurrentHashMap.newKeySet();
    private final Set<String> rebindingKeys = ConcurrentHashMap.newKeySet();

    /**
     * Event NPCs: the plugin creates the NPC itself when the event starts and destroys it when it
     * ends. The {@code shops_npcs} row of such a type is only a spawn point (place, name, skin).
     */
    public static final Set<String> EPHEMERAL_TYPES = Set.of("caravaner", "lostcaravan", "wanderer");
    private static final String TAG_EPHEMERAL = "loveshops_ephemeral";
    /** Event NPCs already hidden in this run: the 30-second scheduler does nothing more for them until their event. */
    private final Set<UUID> hiddenEvent = ConcurrentHashMap.newKeySet();
    /** Event NPCs whose chunk is being loaded asynchronously, so a second sync pass does not queue another load. */
    private final Set<UUID> pendingEventLoads = ConcurrentHashMap.newKeySet();

    public static boolean isEphemeralType(String type) {
        return type != null && EPHEMERAL_TYPES.contains(type.toLowerCase(Locale.ROOT));
    }

    public enum EphemeralAction { CREATE, DESTROY, NONE }

    /** What to do with the event NPC of a spawn point: create it, destroy it, or leave it alone. */
    public static EphemeralAction decide(boolean eventActive, boolean npcExists) {
        if (eventActive && !npcExists) return EphemeralAction.CREATE;
        if (!eventActive && npcExists) return EphemeralAction.DESTROY;
        return EphemeralAction.NONE;
    }

    /** Tagged NPCs nobody tracks any more (left behind by a crash or a restart in the middle of an event). */
    public static <T> List<T> orphans(Collection<T> tagged, Predicate<T> tracked) {
        List<T> out = new ArrayList<>();
        for (T t : tagged) if (!tracked.test(t)) out.add(t);
        return out;
    }

    private NpcBridge bridge() {
        return plugin.getNpcBridge();
    }

    public NpcManager(LoveShops plugin) {
        this.plugin = plugin;
        this.npcKey = new NamespacedKey(plugin, "npc_uuid");
        loadAllNpcs();
    }

    public void loadAllNpcs() {
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try (Connection conn = plugin.getDatabaseManager().getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT * FROM shops_npcs")) {
                ResultSet rs = ps.executeQuery();
                loadedNpcs.clear();
                missingBindings.clear();
                while (rs.next()) {
                    NpcData npc = mapResultSet(rs);
                    loadedNpcs.put(npc.uuid(), npc);
                }
                plugin.getLogger().info("Загружено NPC из базы данных: " + loadedNpcs.size());
                Bukkit.getScheduler().runTask(plugin, this::spawnAllNpcs);
            } catch (SQLException e) {
                plugin.getLogger().severe("Ошибка загрузки NPC: " + e.getMessage());
            }
        });
    }

    /**
     * Creates a new NPC (PLAYER) at the location through the configured NPC provider and registers it in
     * LoveShops. Visibility afterwards follows the schedule (the provider's spawn event is vetoed in
     * {@code NpcListener}; spawnNpcEntity / ensureNpcDespawned).
     */
    public CompletableFuture<NpcData> createNpc(String type, String name, Location loc, String skinOwner) {
        CompletableFuture<NpcData> future = new CompletableFuture<>();
        if (!bridge().available()) {
            future.completeExceptionally(new IllegalStateException("NPC-провайдер '" + bridge().providerId() + "' недоступен"));
            return future;
        }
        UUID npcUuid = UUID.randomUUID();
        if (isEphemeralType(type)) {
            // Only the spawn point is stored; the NPC itself appears with the event.
            return insertNpc(npcUuid, type, name, loc, skinOwner, null);
        }
        Runnable work = () -> {
            try {
                NpcSpec spec = NpcSpec.at(NpcText.section(name), loc).withTags(tagsOf(npcUuid, type));
                if (skinOwner != null && !skinOwner.isEmpty()) spec = spec.withSkinName(skinOwner);
                Optional<NpcHandle> created = bridge().create(spec);
                if (created.isEmpty()) {
                    future.completeExceptionally(new IllegalStateException("NPC-провайдер '" + bridge().providerId() + "' недоступен"));
                    return;
                }
                String key = created.get().key();
                insertNpc(npcUuid, type, name, loc, skinOwner, key).whenComplete((npc, err) -> {
                    if (err != null) {
                        // The provider is main-thread only: the rollback goes back to the main thread too.
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            try {
                                bridge().remove(key);
                            } catch (Exception e) {
                                plugin.getLogger().warning("Откат создания NPC: не удалось снять NPC " + key + ": " + e.getMessage());
                            }
                        });
                        future.completeExceptionally(err);
                    } else {
                        trackedKeys.put(npc.uuid(), key);
                        future.complete(npc);
                    }
                });
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
        };
        if (Bukkit.isPrimaryThread()) work.run();
        else Bukkit.getScheduler().runTask(plugin, work);
        return future;
    }

    private static Map<String, String> tagsOf(UUID uuid, String type) {
        return Map.of(NpcTags.UUID, uuid.toString(), NpcTags.TYPE, type.toLowerCase(Locale.ROOT));
    }

    /**
     * Binds an NPC that already exists in the provider (an admin placed it) to a LoveShops role.
     *
     * @param skinFallback skin for an event spawn point, used only when the NPC has no skin name of its own
     *                     (a texture or no skin)
     */
    public CompletableFuture<NpcData> bindNpc(String type, String npcKey, String displayNameOverride, String boundBy, String skinFallback) {
        if (!Bukkit.isPrimaryThread()) {
            CompletableFuture<NpcData> future = new CompletableFuture<>();
            Bukkit.getScheduler().runTask(plugin, () -> bindNpc(type, npcKey, displayNameOverride, boundBy, skinFallback).whenComplete((npc, err) -> {
                if (err != null) future.completeExceptionally(err); else future.complete(npc);
            }));
            return future;
        }
        if (!bridge().available()) {
            return CompletableFuture.failedFuture(new IllegalStateException("NPC-провайдер '" + bridge().providerId() + "' недоступен"));
        }
        Optional<NpcHandle> found = bridge().byKey(npcKey);
        if (found.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("NPC #" + npcKey + " не найден у провайдера '" + bridge().providerId() + "'"));
        }
        NpcHandle handle = found.get();
        if (rebindingKeys.contains(handle.key()) || NpcLookup.carriesIdentity(handle))
            return CompletableFuture.failedFuture(new IllegalStateException("Этот NPC уже занят другой привязкой."));
        String name = (displayNameOverride != null && !displayNameOverride.isBlank()) ? displayNameOverride : handle.name();
        Location loc = handle.location();
        if (loc == null || loc.getWorld() == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("У NPC #" + npcKey + " нет известного местоположения"));
        }
        UUID npcUuid = UUID.randomUUID();
        if (isEphemeralType(type)) {
            // The NPC's own skin name wins; the fallback is used only when the NPC has none.
            String skin = handle.skinName().filter(s -> !s.isBlank())
                    .orElse(skinFallback != null && !skinFallback.isBlank() ? skinFallback : boundBy);
            // Take place and name of the NPC as a spawn point, then remove it: the plugin creates its own.
            Location point = loc.clone();
            try {
                bridge().remove(handle.key());
            } catch (Exception e) {
                plugin.getLogger().warning("Не удалось убрать привязанный NPC #" + npcKey + ": " + e.getMessage());
            }
            return insertNpc(npcUuid, type, name, point, skin, null);
        }
        applyTags(handle, npcUuid, type);
        return insertNpc(npcUuid, type, name, loc, boundBy, handle.key()).whenComplete((npc, err) -> {
            if (err == null && npc != null) {
                trackedKeys.put(npc.uuid(), handle.key());
            } else {
                // The row was not written: the NPC must not stay claimed by a row that does not exist.
                Bukkit.getScheduler().runTask(plugin, () -> {
                    handle.tag(NpcTags.UUID, null);
                    handle.tag(NpcTags.TYPE, null);
                });
            }
        });
    }

    /**
     * Reconnects an existing role without deleting its ID, prices, schedule or related bank data.
     * Main thread only.
     */
    public CompletableFuture<NpcData> rebindNpc(int rowId, String providerKey) {
        if (!Bukkit.isPrimaryThread())
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Main thread required"));
        NpcData before =
                loadedNpcs.values().stream().filter(n -> n.id() == rowId).findFirst().orElse(null);
        if (before == null)
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Запись NPC не найдена."));
        if (isEphemeralType(before.type()))
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException(
                            "Это точка события, а не постоянная привязка NPC."));
        NpcHandle target = bridge().byKey(providerKey).orElse(null);
        if (target == null)
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException(
                            "NPC назначения не найден у выбранного провайдера."));
        if (NpcLookup.claimedByOtherRole(target, before.uuid()))
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("NPC назначения уже занят другой ролью."));
        Location at = target.location();
        if (at == null || at.getWorld() == null)
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Местоположение NPC недоступно."));
        if (!rebinding.add(before.uuid()))
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Перепривязка уже выполняется."));
        if (!rebindingKeys.add(target.key())) {
            rebinding.remove(before.uuid());
            return CompletableFuture.failedFuture(
                    new IllegalStateException("NPC назначения занят другой перепривязкой."));
        }
        var after =
                dev.lovelace.loveshops.npc.NpcRebind.target(
                        before,
                        target.key(),
                        at.getWorld().getName(),
                        at.getX(),
                        at.getY(),
                        at.getZ(),
                        at.getYaw(),
                        at.getPitch(),
                        System.currentTimeMillis() / 1000);
        NpcHandle previous = findHandle(before);
        var result = new CompletableFuture<NpcData>();
        Bukkit.getAsyncScheduler()
                .runNow(
                        plugin,
                        task -> {
                            Throwable failure = null;
                            try (Connection connection =
                                    plugin.getDatabaseManager().getConnection()) {
                                dev.lovelace.loveshops.npc.NpcRebind.write(
                                        connection, before, after);
                            } catch (Exception e) {
                                failure = e;
                            }
                            Throwable error = failure;
                            Bukkit.getScheduler()
                                    .runTask(
                                            plugin,
                                            () -> {
                                                try {
                                                    if (error != null) {
                                                        result.completeExceptionally(error);
                                                        return;
                                                    }
                                                    loadedNpcs.put(after.uuid(), after);
                                                    trackedKeys.put(after.uuid(), target.key());
                                                    spawnedEntities.remove(after.uuid());
                                                    missingBindings.remove(after.uuid());
                                                    if (previous != null
                                                            && !previous.key().equals(target.key())
                                                            && previous.tag(NpcTags.UUID)
                                                                    .filter(
                                                                            before.uuid().toString()
                                                                                    ::equals)
                                                                    .isPresent()) {
                                                        previous.tag(NpcTags.UUID, null);
                                                        previous.tag(NpcTags.TYPE, null);
                                                    }
                                                    applyTags(target, after.uuid(), after.type());
                                                    spawnNpcEntity(after);
                                                    result.complete(after);
                                                } catch (Exception e) {
                                                    result.completeExceptionally(e);
                                                } finally {
                                                    rebinding.remove(before.uuid());
                                                    rebindingKeys.remove(target.key());
                                                }
                                            });
                        });
        return result;
    }

    private void applyTags(NpcHandle handle, UUID uuid, String type) {
        handle.tag(NpcTags.UUID, uuid.toString());
        handle.tag(NpcTags.TYPE, type.toLowerCase(Locale.ROOT));
    }

    private CompletableFuture<NpcData> insertNpc(UUID npcUuid, String type, String name, Location loc, String skinOwner, String npcKey) {
        CompletableFuture<NpcData> future = new CompletableFuture<>();

        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            String sql = """
                INSERT INTO shops_npcs (uuid, type, world, x, y, z, yaw, pitch, name, display_name, skin_owner, citizens_id, npc_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
            try (Connection conn = plugin.getDatabaseManager().getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, npcUuid.toString());
                ps.setString(2, type.toLowerCase());
                ps.setString(3, loc.getWorld().getName());
                ps.setDouble(4, loc.getX());
                ps.setDouble(5, loc.getY());
                ps.setDouble(6, loc.getZ());
                ps.setFloat(7, loc.getYaw());
                ps.setFloat(8, loc.getPitch());
                ps.setString(9, name);
                ps.setString(10, "<gold>" + name + "</gold>");
                ps.setString(11, skinOwner != null ? skinOwner : "Steve");
                // The text key, and for a numeric (Citizens) key the old INTEGER column too.
                NpcKeys.write(ps, 13, 12, npcKey);

                ps.executeUpdate();
                ResultSet rs = ps.getGeneratedKeys();
                int generatedId = rs.next() ? rs.getInt(1) : 0;

                NpcData npcData = new NpcData(
                    generatedId, npcUuid, type.toLowerCase(), loc.getWorld().getName(),
                    loc.getX(), loc.getY(), loc.getZ(), loc.getYaw(), loc.getPitch(),
                    name, "<gold>" + name + "</gold>", skinOwner, npcKey == null || npcKey.isBlank() ? null : npcKey.trim(),
                    System.currentTimeMillis() / 1000, System.currentTimeMillis() / 1000
                );

                loadedNpcs.put(npcUuid, npcData);
                Bukkit.getScheduler().runTask(plugin, () -> spawnNpcEntity(npcData));
                future.complete(npcData);
            } catch (SQLException e) {
                plugin.getLogger().severe("Ошибка создания NPC: " + e.getMessage());
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    public CompletableFuture<Boolean> deleteNpc(UUID npcUuid) {
        if (rebinding.contains(npcUuid))
            return CompletableFuture.failedFuture(new IllegalStateException("Дождитесь перепривязки NPC."));
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        NpcData existing = loadedNpcs.get(npcUuid);
        String npcKey = existing != null ? existing.npcKey() : null;

        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try (Connection conn = plugin.getDatabaseManager().getConnection();
                 PreparedStatement ps = conn.prepareStatement("DELETE FROM shops_npcs WHERE uuid = ?")) {
                ps.setString(1, npcUuid.toString());
                int rows = ps.executeUpdate();
                if (rows > 0) {
                    loadedNpcs.remove(npcUuid);
                    missingBindings.remove(npcUuid);
                    Bukkit.getScheduler().runTask(plugin, () -> destroyNpcEntity(npcUuid, npcKey));
                    future.complete(true);
                } else {
                    future.complete(false);
                }
            } catch (SQLException e) {
                plugin.getLogger().severe("Ошибка удаления NPC: " + e.getMessage());
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    public boolean isNpcAllowedToSpawn(NpcData npc) {
        if (npc == null) return false;
        return isTypeAllowedToSpawn(npc.type());
    }

    public boolean isTypeAllowedToSpawn(String type) {
        if (type == null) return false;
        String t = type.toLowerCase(Locale.ROOT);
        if (t.equals("seller") || t.equals("buyer") || t.equals("auctioneer") || t.equals("flea")) {
            return false;
        }
        if (t.equals("wanderer")) {
            return plugin.getWandererManager().isWandererActive();
        }
        if (t.equals("caravaner")) {
            return plugin.getDailyCaravanManager() != null && plugin.getDailyCaravanManager().isCaravanerActive();
        }
        if (t.equals("commissioner")) {
            return plugin.getCommissionManager() != null && plugin.getCommissionManager().isEnabled();
        }
        if (t.equals("lostcaravan")) {
            return plugin.getLostCaravanManager() != null && plugin.getLostCaravanManager().isEventActive();
        }
        return true;
    }

    public void spawnNpcEntity(NpcData npc) {
        if (npc == null) return;
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(plugin, () -> spawnNpcEntity(npc));
            return;
        }

        if (isEphemeralType(npc.type())) {
            syncEphemeral(npc);
            return;
        }

        if (!isNpcAllowedToSpawn(npc)) {
            ensureNpcDespawned(npc.uuid());
            return;
        }

        World world = Bukkit.getWorld(npc.world());
        if (world == null) return;

        // The provider may register late; until it does there is nothing to show (one warning is logged).
        if (!bridge().available()) return;

        Location loc = new Location(world, npc.x(), npc.y(), npc.z(), npc.yaw(), npc.pitch());
        int cx = loc.getBlockX() >> 4, cz = loc.getBlockZ() >> 4;
        if (chunkLoaded(world, cx, cz)) {
            spawnProviderNpc(npc, loc);
            return;
        }
        // Never load a chunk synchronously here: at startup every NPC in an unloaded chunk blocked the main thread
        // (300+ ms in one log). The row is re-read after the load, because it may have been removed or edited meanwhile.
        world.getChunkAtAsync(cx, cz).thenAccept(chunk -> Bukkit.getScheduler().runTask(plugin, () -> {
            NpcData current = loadedNpcs.get(npc.uuid());
            if (current == null || !plugin.isEnabled()) return;
            spawnProviderNpc(current, new Location(world, current.x(), current.y(), current.z(), current.yaw(), current.pitch()));
        })).exceptionally(t -> {
            plugin.getLogger().warning("NPC " + npc.uuid() + ": не удалось загрузить чанк: " + t.getMessage());
            return null;
        });
    }

    /** End index (exclusive) of the batch that starts at {@code from}; {@code size} below 1 is treated as 1. */
    static int batchEnd(int from, int size, int total) {
        return Math.min(total, from + Math.max(1, size));
    }

    /**
     * Finds the provider NPC of a row: the one we already track, the one its key names, or (after an id change
     * or a provider switch) the one tagged with the row's uuid.
     */
    private NpcHandle findHandle(NpcData npc) {
        String tracked = trackedKeys.get(npc.uuid());
        if (tracked != null) {
            Optional<NpcHandle> h = bridge().byKey(tracked);
            if (h.isPresent() && NpcLookup.confirmsStoredBinding(h.get(), npc)) return h.get();
        }
        if (npc.npcKey() != null) {
            Optional<NpcHandle> h = bridge().byKey(npc.npcKey());
            if (h.isPresent() && NpcLookup.confirmsStoredBinding(h.get(), npc)) return h.get();
        }
        List<NpcHandle> tagged = bridge().withTag(NpcTags.UUID, npc.uuid().toString());
        return tagged.stream().filter(h -> !NpcLookup.claimedByOtherRole(h, npc.uuid())).findFirst().orElse(null);
    }

    /** Makes sure the NPC carries this row's tags; {@code true} when it had to be (re)tagged. */
    private boolean ensureTags(NpcHandle handle, NpcData npc) {
        return NpcLookup.ensureTags(handle, npc.uuid(), npc.type());
    }

    private void spawnProviderNpc(NpcData npc, Location loc) {
        try {
            NpcHandle handle = findHandle(npc);
            boolean bound = npc.npcKey() != null;

            if (handle == null && bound) {
                if (missingBindings.add(npc.uuid()))
                    plugin.getLogger().warning("LoveShops NPC #" + npc.id() + " (" + npc.type()
                            + ") привязан к NPC #" + npc.npcKey() + " провайдера '" + bridge().providerId()
                            + "', но NPC не найден или старая числовая привязка не подтверждена."
                            + " Запись и настройки сохранены. Перепривязка без удаления:"
                            + " /loveshopsadmin npc rebind " + npc.id() + " <номер или ключ NPC>");
                return;
            }
            if (handle == null) {
                NpcSpec spec = NpcSpec.at(NpcText.section(npc.name()), loc).withTags(tagsOf(npc.uuid(), npc.type()));
                if (npc.skinOwner() != null && !npc.skinOwner().isEmpty()) spec = spec.withSkinName(npc.skinOwner());
                // create() spawns the NPC where we ask for it.
                hiddenEvent.remove(npc.uuid());
            bridge().create(spec).ifPresent(created -> trackedKeys.put(npc.uuid(), created.key()));
                return;
            }

            missingBindings.remove(npc.uuid());
            // An NPC bound before the tags moved to the provider's own storage carries none: tag it from the row.
            if (ensureTags(handle, npc)) retagged++;
            trackedKeys.put(npc.uuid(), handle.key());

            if (handle.spawned() && !sameSpot(handle.location(), loc)) {
                handle.teleport(loc);
            }
            // The row wants this NPC in the world: a bound NPC the provider hid is shown again. The schedule
            // veto (NpcSpawnEvent) still applies: a refused spawn leaves it hidden.
            if (!handle.spawned()) handle.spawn();
        } catch (Exception e) {
            plugin.getLogger().warning("Ошибка спавна NPC: " + e.getMessage());
        }
    }

    private static boolean sameSpot(Location a, Location b) {
        if (a == null || b == null || a.getWorld() == null || !a.getWorld().equals(b.getWorld())) return false;
        return a.distanceSquared(b) < 0.0004;
    }

    public void ensureNpcDespawned(UUID npcUuid) {
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(plugin, () -> ensureNpcDespawned(npcUuid));
            return;
        }
        NpcData known = loadedNpcs.get(npcUuid);
        if (known != null && isEphemeralType(known.type())) {
            // Schedulers call this every 30 s for an inactive event: nothing tracked means nothing to scan for.
            if (!hiddenEvent.contains(npcUuid)) destroyEphemeral(known);
            return;
        }
        Entity entity = spawnedEntities.get(npcUuid);
        if (entity != null && entity.isValid()) {
            entity.remove();
            spawnedEntities.remove(npcUuid);
        }

        if (known == null || !bridge().available()) return;
        NpcHandle handle = findHandle(known);
        if (handle == null) return;
        trackedKeys.put(npcUuid, handle.key());
        // The provider keeps the NPC (place, skin, tags) and only takes it out of the world.
        handle.despawn();
    }

    public void despawnNpcEntity(UUID npcUuid) {
        ensureNpcDespawned(npcUuid);
    }

    /** Destroys the provider NPC of a deleted row. */
    private void destroyNpcEntity(UUID npcUuid, String npcKey) {
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(plugin, () -> destroyNpcEntity(npcUuid, npcKey));
            return;
        }
        Entity entity = spawnedEntities.remove(npcUuid);
        if (entity != null && entity.isValid()) {
            entity.remove();
        }
        hiddenEvent.remove(npcUuid);
        String key = trackedKeys.remove(npcUuid);
        if (key == null) key = npcKey;
        try {
            if (key != null) {
                bridge().remove(key);
            } else if (bridge().available()) {
                // An event spawn point has no bound key: its hidden provider NPC is found by the row tag.
                for (NpcHandle leftover : bridge().withTag(NpcTags.UUID, npcUuid.toString())) bridge().remove(leftover.key());
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Не удалось уничтожить NPC: " + e.getMessage());
        }
    }

    public void spawnAllNpcs() {
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(plugin, this::spawnAllNpcs);
            return;
        }
        if (bridge().available()) {
            migrateBoundEventNpcs();
            purgeOrphanEventNpcs();
        }
        retagged = 0;
        // Spawn in small batches over several ticks: one pass over every NPC held the main thread for 300+ ms at start.
        spawnBatch(new ArrayList<>(loadedNpcs.values()), 0, Math.max(1, plugin.getConfig().getInt("npc.spawn-batch-size", 4)));
    }

    private void spawnBatch(List<NpcData> queue, int from, int size) {
        if (!plugin.isEnabled()) return;
        int end = batchEnd(from, size, queue.size());
        for (int i = from; i < end; i++) {
            spawnNpcEntity(queue.get(i));
        }
        if (end < queue.size()) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> spawnBatch(queue, end, size), 1L);
            return;
        }
        if (retagged > 0) {
            plugin.getLogger().info("NPC: повторно помечено NPC провайдера '" + bridge().providerId()
                + "' по записям БД (метки старого формата не читаются): " + retagged);
        }
    }

    // ------------------------------------------------------------------ event NPCs

    private NpcHandle liveEventNpc(NpcData npc) {
        String key = trackedKeys.get(npc.uuid());
        if (key == null) return null;
        return bridge().byKey(key).filter(NpcHandle::spawned).orElse(null);
    }

    /** Creates or destroys the event NPC of a spawn point according to whether its event runs. */
    private void syncEphemeral(NpcData npc) {
        if (!bridge().available()) return;
        boolean exists = liveEventNpc(npc) != null;
        switch (decide(isNpcAllowedToSpawn(npc), exists)) {
            case CREATE -> createEventNpc(npc);
            case DESTROY -> destroyEphemeral(npc);
            case NONE -> { }
        }
    }

    /** The event NPC of a spawn point the provider still keeps (hidden between events), or null. */
    private NpcHandle hiddenEventNpc(NpcData npc) {
        String key = trackedKeys.get(npc.uuid());
        if (key != null) {
            NpcHandle byKey = bridge().byKey(key).orElse(null);
            if (byKey != null) return byKey;
            trackedKeys.remove(npc.uuid(), key);
        }
        List<NpcHandle> tagged = bridge().withTag(NpcTags.UUID, npc.uuid().toString());
        return tagged.isEmpty() ? null : tagged.get(0);
    }

    private void createEventNpc(NpcData npc) {
        World world = Bukkit.getWorld(npc.world());
        if (world == null) return;
        // 2026-11-30: between events the NPC is only hidden (despawn), never removed, so the name, skin (a name or a
        // ready texture), place and hologram the owner set up in the provider survive every event and restart.
        // Before it was destroyed and rebuilt from the row, which only knew the skin NAME: a texture skin and later
        // edits were lost each time.
        NpcHandle hidden = hiddenEventNpc(npc);
        if (hidden != null) {
            trackedKeys.put(npc.uuid(), hidden.key());
            hiddenEvent.remove(npc.uuid());
            if (!hidden.spawned()) hidden.spawn();
            return;
        }
        try {
            Location loc = new Location(world, npc.x(), npc.y(), npc.z(), npc.yaw(), npc.pitch());
            int cx = loc.getBlockX() >> 4, cz = loc.getBlockZ() >> 4;
            if (!chunkLoaded(world, cx, cz)) {
                // A synchronous load here generated a missing chunk on the main thread (4.8 s freeze when the daily caravan
                // arrived). Load it asynchronously and run the whole decision again: the row, the event state and the
                // provider NPC may all have changed meanwhile. One pending load per NPC; a failed load is only logged.
                if (!pendingEventLoads.add(npc.uuid())) return;
                world.getChunkAtAsync(cx, cz).whenComplete((chunk, failure) -> {
                    if (!plugin.isEnabled()) return;
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        pendingEventLoads.remove(npc.uuid());
                        if (failure != null) {
                            plugin.getLogger().warning("NPC события " + npc.type() + ": не удалось загрузить чанк: " + failure.getMessage());
                            return;
                        }
                        NpcData current = loadedNpcs.get(npc.uuid());
                        if (current != null) spawnNpcEntity(current);
                    });
                });
                return;
            }
            Map<String, String> tags = new HashMap<>(tagsOf(npc.uuid(), npc.type()));
            tags.put(NpcTags.EPHEMERAL, "true");
            NpcSpec spec = NpcSpec.at(NpcText.section(npc.name()), loc).withTags(tags);
            if (npc.skinOwner() != null && !npc.skinOwner().isEmpty()) spec = spec.withSkinName(npc.skinOwner());
            bridge().create(spec).ifPresent(created -> trackedKeys.put(npc.uuid(), created.key()));
        } catch (Exception e) {
            plugin.getLogger().warning("Не удалось создать NPC события " + npc.type() + ": " + e.getMessage());
        }
    }

    /** Removes the event NPC for good (not hidden): open menus are closed first. */
    private void destroyEphemeral(NpcData npc) {
        // Already hidden in this run: nothing more to do until the event comes again.
        if (hiddenEvent.contains(npc.uuid())) return;
        closeMenus(npc.type());
        String key = trackedKeys.get(npc.uuid());
        if (key == null && bridge().available()) {
            List<NpcHandle> tagged = bridge().withTag(NpcTags.UUID, npc.uuid().toString());
            if (!tagged.isEmpty()) key = tagged.get(0).key();
        }
        if (key == null) return;
        NpcHandle current = bridge().byKey(key).orElse(null);
        if (current == null) {
            trackedKeys.remove(npc.uuid(), key);
            return;
        }
        // The look is remembered only from a NPC that is in the world (it has an entity to read); hiding is always issued,
        // it is idempotent, and it is what keeps the NPC out of the world if the NpcSpawnEvent veto of this plugin is gone.
        if (current.spawned() && !rememberName(npc, current)) return;
        try {
            // Hidden, not removed: the provider keeps place, name, skin, tags and hologram for the next event.
            current.despawn();
            trackedKeys.put(npc.uuid(), key);
            hiddenEvent.add(npc.uuid());
        } catch (Exception e) {
            plugin.getLogger().warning("Не удалось убрать NPC события " + npc.type() + ": " + e.getMessage());
        }
    }

    /**
     * Capture provider edits before an event NPC is destroyed; a failed save keeps it for retry. Both the name and
     * the skin (the player whose skin the NPC wears) are remembered, so the NPC comes back looking the way it was
     * set up; before only the name survived and the chosen skin was lost with every event.
     */
    private boolean rememberName(NpcData row, NpcHandle handle) {
        String name = handle.name();
        String skin = handle.skinName().filter(s -> !s.isBlank()).orElse(null);
        boolean nameChanged = NpcNames.changed(row, name);
        boolean skinChanged = skin != null && !skin.equals(row.skinOwner());
        if (!nameChanged && !skinChanged) return true;
        try (Connection conn = plugin.getDatabaseManager().getConnection()) {
            // Name and skin are saved together or not at all, so a failed retry never meets a half-written row.
            conn.setAutoCommit(false);
            NpcData saved;
            try {
                saved = NpcNames.write(conn, row, name);
                if (skinChanged) {
                    long now = System.currentTimeMillis() / 1000;
                    try (var update = conn.prepareStatement("UPDATE shops_npcs SET skin_owner=?,updated_at=? WHERE uuid=?")) {
                        update.setString(1, skin);
                        update.setLong(2, now);
                        update.setString(3, saved.uuid().toString());
                        update.executeUpdate();
                    }
                    saved = new NpcData(saved.id(), saved.uuid(), saved.type(), saved.world(), saved.x(), saved.y(), saved.z(),
                            saved.yaw(), saved.pitch(), saved.name(), saved.displayName(), skin, saved.npcKey(),
                            saved.createdAt(), now);
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                // The connection may be shared or pooled: hand it back in autocommit mode.
                conn.setAutoCommit(true);
            }
            loadedNpcs.put(saved.uuid(), saved);
            return true;
        } catch (SQLException e) {
            plugin.getLogger().warning("Не удалось сохранить имя и скин NPC #" + row.id() + ": " + e.getMessage());
            return false;
        }
    }

    /** Closes the menus of an event NPC for everybody who still has one open. */
    public void closeMenus(String type) {
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
            var top = p.getOpenInventory().getTopInventory();
            var holder = top.getHolder();
            boolean match = switch (type.toLowerCase(Locale.ROOT)) {
                case "caravaner" -> holder instanceof dev.lovelace.loveshops.gui.DailyCaravanGui;
                case "lostcaravan" -> holder instanceof dev.lovelace.loveshops.gui.LostCaravanEntryGui
                        || holder instanceof dev.lovelace.loveshops.gui.LostCaravanAuctionGui
                        || holder instanceof dev.lovelace.loveshops.gui.LostCaravanInstantGui;
                case "wanderer" -> {
                    String title = plain.serialize(p.getOpenInventory().title());
                    yield title.contains(dev.lovelace.loveshops.gui.WandererShopGui.TITLE)
                            || title.contains(dev.lovelace.loveshops.gui.WandererDealGui.TITLE)
                            || title.contains(dev.lovelace.loveshops.gui.WandererWaitingGui.TITLE);
                }
                default -> false;
            };
            if (match) p.closeInventory();
        }
    }

    /** Old rows were bound to an NPC; the spawn point keeps its place, name and skin and the NPC goes. */
    private void migrateBoundEventNpcs() {
        List<String> migrated = new ArrayList<>();
        for (NpcData npc : new ArrayList<>(loadedNpcs.values())) {
            if (!isEphemeralType(npc.type()) || npc.npcKey() == null) continue;
            NpcHandle handle = bridge().byKey(npc.npcKey()).orElse(null);
            if (handle != null) {
                if (!rememberName(npc, handle)) {
                    trackedKeys.put(npc.uuid(), handle.key());
                    continue;
                }
                npc = loadedNpcs.get(npc.uuid());
            }
            // The NPC's own skin name is kept; the row keeps its skin when the NPC has none (a texture or no skin).
            String skin = handle != null ? handle.skinName().filter(s -> !s.isBlank()).orElse(npc.skinOwner()) : npc.skinOwner();
            Location where = handle != null ? handle.location() : null;
            NpcData fresh = new NpcData(npc.id(), npc.uuid(), npc.type(), npc.world(),
                    where != null ? where.getX() : npc.x(), where != null ? where.getY() : npc.y(),
                    where != null ? where.getZ() : npc.z(), where != null ? where.getYaw() : npc.yaw(),
                    where != null ? where.getPitch() : npc.pitch(), npc.name(), npc.displayName(),
                    skin, null, npc.createdAt(), System.currentTimeMillis() / 1000);
            try (Connection conn = plugin.getDatabaseManager().getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE shops_npcs SET citizens_id = NULL, npc_key = NULL, skin_owner = ?, x = ?, y = ?, z = ?, yaw = ?, pitch = ?, updated_at = ? WHERE uuid = ?")) {
                ps.setString(1, fresh.skinOwner());
                ps.setDouble(2, fresh.x());
                ps.setDouble(3, fresh.y());
                ps.setDouble(4, fresh.z());
                ps.setFloat(5, fresh.yaw());
                ps.setFloat(6, fresh.pitch());
                ps.setLong(7, fresh.updatedAt());
                ps.setString(8, npc.uuid().toString());
                ps.executeUpdate();
            } catch (SQLException e) {
                plugin.getLogger().severe("Миграция NPC #" + npc.id() + " не удалась: " + e.getMessage());
                continue;
            }
            loadedNpcs.put(fresh.uuid(), fresh);
            if (handle != null) {
                try {
                    bridge().remove(handle.key());
                } catch (Exception e) {
                    plugin.getLogger().warning("Не удалось убрать старый NPC #" + npc.npcKey() + ": " + e.getMessage());
                }
            }
            migrated.add("#" + npc.id() + " " + npc.type());
        }
        if (!migrated.isEmpty()) {
            plugin.getLogger().warning("NPC событий больше не привязаны к чужим NPC, плагин создаёт их сам. Перенесены точки: " + String.join(", ", migrated));
        }
    }

    /** Event NPCs of a previous run (crash, restart during an event) are removed; a running event gets a fresh one. */
    private void purgeOrphanEventNpcs() {
        List<NpcHandle> tagged = bridge().withTag(NpcTags.EPHEMERAL);
        Set<String> live = new HashSet<>(trackedKeys.values());
        for (NpcHandle orphan : orphans(tagged, h -> live.contains(h.key()))) {
            NpcData row = NpcLookup.resolve(loadedNpcs, orphan).data();
            if (row != null && !rememberName(row, orphan)) {
                trackedKeys.put(row.uuid(), orphan.key());
                continue;
            }
            if (row != null) {
                // The spawn point still exists: keep the NPC (and the look set up for it), only hide it until its event.
                trackedKeys.put(row.uuid(), orphan.key());
                orphan.despawn();
                hiddenEvent.add(row.uuid());
                continue;
            }
            try {
                bridge().remove(orphan.key());
            } catch (Exception e) {
                plugin.getLogger().warning("Не удалось убрать забытый NPC события: " + e.getMessage());
            }
        }
    }

    public void despawnAllNpcs() {
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(plugin, this::despawnAllNpcs);
            return;
        }
        for (UUID uuid : new HashSet<>(spawnedEntities.keySet())) {
            despawnNpcEntity(uuid);
        }
        for (UUID uuid : new HashSet<>(trackedKeys.keySet())) {
            despawnNpcEntity(uuid);
        }
    }

    public NpcData getNpcByUuid(UUID uuid) {
        if (uuid == null) return null;
        return loadedNpcs.get(uuid);
    }

    public NpcData getNpcById(int id) {
        for (NpcData npc : loadedNpcs.values()) {
            if (npc.id() == id) return npc;
        }
        return null;
    }

    /** The row bound to the NPC with this provider key (for Citizens: its numeric id as text). */
    public Optional<NpcData> getNpcByKey(String npcKey) {
        if (npcKey == null || npcKey.isBlank()) return Optional.empty();
        String key = npcKey.trim();
        return loadedNpcs.values().stream()
            .filter(n -> key.equals(n.npcKey()))
            .findFirst();
    }

    /**
     * The row an NPC of the configured provider belongs to: by its uuid tag first, then by the key stored in
     * the row. The key path is the legacy fallback - an NPC bound before tags moved into the provider's own
     * storage has no tag, and is tagged here from its row so the next lookup finds it directly.
     */
    public NpcData resolve(NpcHandle npc) {
        if (npc == null || !bridge().owns(npc)) return null;
        NpcLookup.Resolution found = NpcLookup.resolve(loadedNpcs, npc);
        if (found.viaKey()) {
            ensureTags(npc, found.data());
        }
        return found.data();
    }

    public Optional<NpcData> getNpcFromEntity(Entity entity) {
        if (entity == null) return Optional.empty();
        String uuidStr = entity.getPersistentDataContainer().get(npcKey, PersistentDataType.STRING);
        if (uuidStr != null) {
            try {
                UUID uuid = UUID.fromString(uuidStr);
                return Optional.ofNullable(loadedNpcs.get(uuid));
            } catch (IllegalArgumentException ignored) {}
        }
        return Optional.empty();
    }

    public Collection<NpcData> getAllNpcs() {
        return Collections.unmodifiableCollection(loadedNpcs.values());
    }

    public List<NpcData> getNpcsByType(String type) {
        return loadedNpcs.values().stream()
            .filter(n -> n.type().equalsIgnoreCase(type))
            .toList();
    }

    public Optional<NpcData> getNpcNear(Location loc, double radius) {
        if (loc == null || loc.getWorld() == null) return Optional.empty();
        return loadedNpcs.values().stream()
            .filter(n -> n.world().equals(loc.getWorld().getName()))
            .filter(n -> {
                double dx = n.x() - loc.getX();
                double dy = n.y() - loc.getY();
                double dz = n.z() - loc.getZ();
                return (dx * dx + dy * dy + dz * dz) <= (radius * radius);
            })
            .findFirst();
    }

    private NpcData mapResultSet(ResultSet rs) throws SQLException {
        // npc_key first; the old citizens_id column is the fallback for a row the key migration has not filled.
        String npcKey = NpcKeys.read(rs, "npc_key", "citizens_id");
        return new NpcData(
            rs.getInt("id"),
            UUID.fromString(rs.getString("uuid")),
            rs.getString("type"),
            rs.getString("world"),
            rs.getDouble("x"),
            rs.getDouble("y"),
            rs.getDouble("z"),
            rs.getFloat("yaw"),
            rs.getFloat("pitch"),
            rs.getString("name"),
            rs.getString("display_name"),
            rs.getString("skin_owner"),
            npcKey,
            rs.getLong("created_at"),
            rs.getLong("updated_at")
        );
    }

    /**
     * World#isChunkLoaded that treats a core refusing the question as "not loaded": Soulshale throws
     * IllegalStateException("Chunk state: not loaded or not found") for a chunk it does not hold.
     */
    private static boolean chunkLoaded(org.bukkit.World w, int cx, int cz) {
        try {
            return w.isChunkLoaded(cx, cz);
        } catch (IllegalStateException e) {
            return false;
        }
    }
}
