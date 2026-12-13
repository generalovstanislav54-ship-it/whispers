package com.everfall.whispers;

import com.mojang.datafixers.util.Pair;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class Whispers implements ModInitializer {
    private static final String TARGET = "ItzDedpul";
    private static final String[] EVENTS = {"whisper", "cave", "steps", "thud", "behind",
            "message", "nausea", "darkness", "particles", "double"};
    private static final String[] MESSAGES = {"Ты здесь один?", "Я вижу тебя", "Не оборачивайся",
            "Они уже рядом", "Ты ведь тоже это слышишь?"};

    private final Random random = new Random();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private boolean enabled = true;

    private static final class Session {
        boolean test;
        boolean manual;
        int testIndex;
        int wait;
        String last = "";
        int steps;
        int stepDelay;
        ArmorStand ghost;
        ServerLevel ghostLevel;
        int ghostTicks;
        boolean mimic;
        Vec3 offset;
        final ArrayDeque<double[]> history = new ArrayDeque<>();
    }

    @Override
    public void onInitialize() {
        load();
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> sessions.remove(handler.player.getUUID()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> sessions.clear());
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
                Commands.literal("whispers").requires(source -> source.hasPermission(2))
                        .then(Commands.literal("test").executes(c -> test(c.getSource())))
                        .then(Commands.literal("double")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(c -> summonDouble(c.getSource(), EntityArgument.getPlayer(c, "player")))))
                        .then(Commands.literal("stop").executes(c -> stop(c.getSource())))
                        .then(Commands.literal("status").executes(c -> status(c.getSource())))
                        .then(Commands.literal("on").executes(c -> toggle(c.getSource(), true)))
                        .then(Commands.literal("off").executes(c -> toggle(c.getSource(), false)))));
    }

    // ---------- команды ----------
    private int test(CommandSourceStack source) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        Session old = sessions.get(player.getUUID());
        if (old != null) removeGhost(player, old);
        Session s = new Session();
        s.test = true;
        s.wait = 20;
        sessions.put(player.getUUID(), s);
        reply(source, "Тест запущен: все события по очереди, примерно минута.");
        return 1;
    }

    // двойник сразу и без сообщений цели
    private int summonDouble(CommandSourceStack source, ServerPlayer player) {
        Session s = sessions.get(player.getUUID());
        if (s == null) {
            s = new Session();
            s.manual = true;
            s.wait = Integer.MAX_VALUE;
            sessions.put(player.getUUID(), s);
        }
        spawnGhost(player, s);
        if (s.ghost == null) {
            reply(source, "Нет подходящего места для двойника. Попробуй ещё раз на открытой местности.");
            return 0;
        }
        reply(source, "Двойник появился у " + player.getGameProfile().getName() + ".");
        return 1;
    }

    private int stop(CommandSourceStack source) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        Session s = sessions.get(player.getUUID());
        if (s == null || !s.test) {
            reply(source, "Тест не запущен.");
            return 0;
        }
        removeGhost(player, s);
        sessions.remove(player.getUUID());
        reply(source, "Тест остановлен.");
        return 1;
    }

    private int status(CommandSourceStack source) {
        boolean online = source.getServer().getPlayerList().getPlayers().stream().anyMatch(this::isTarget);
        long tests = sessions.values().stream().filter(s -> s.test).count();
        reply(source, "События: " + (enabled ? "включены" : "выключены") + "; " + TARGET
                + (online ? " на сервере" : " не в игре") + "; тестов: " + tests);
        return 1;
    }

    private int toggle(CommandSourceStack source, boolean value) {
        enabled = value;
        save();
        reply(source, value ? "События включены." : "События выключены.");
        return 1;
    }

    private void reply(CommandSourceStack source, String text) {
        source.sendSuccess(() -> Component.literal("[Whispers] " + text), false);
    }

    // ---------- настройки ----------
    private Path config() {
        return FabricLoader.getInstance().getConfigDir().resolve("everfall_whispers.txt");
    }

    private void load() {
        try {
            if (Files.exists(config())) enabled = !Files.readString(config()).trim().equals("off");
        } catch (IOException e) {
            System.err.println("[Whispers] Не удалось прочитать настройки: " + e);
        }
    }

    private void save() {
        try {
            Files.writeString(config(), enabled ? "on" : "off");
        } catch (IOException e) {
            System.err.println("[Whispers] Не удалось сохранить настройки: " + e);
        }
    }

    // ---------- цикл ----------
    private boolean isTarget(ServerPlayer player) {
        return player.getGameProfile().getName().equalsIgnoreCase(TARGET);
    }

    private void tick(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            Session s = sessions.get(player.getUUID());
            if (s == null) {
                if (!enabled || !isTarget(player)) continue;
                s = new Session();
                s.wait = between(600, 1200);
                sessions.put(player.getUUID(), s);
            }
            if (s.manual ? s.ghost == null : !s.test && !enabled) {
                removeGhost(player, s);
                sessions.remove(player.getUUID());
                continue;
            }
            if (!player.isAlive()) {
                removeGhost(player, s);
                continue;
            }
            tickSteps(player, s);
            tickGhost(player, s);
            if (--s.wait > 0) continue;
            if (s.test) {
                if (s.testIndex >= EVENTS.length) {
                    removeGhost(player, s);
                    sessions.remove(player.getUUID());
                    player.sendSystemMessage(Component.literal("[Whispers] Тест завершён."));
                    continue;
                }
                String event = EVENTS[s.testIndex++];
                player.sendSystemMessage(Component.literal("[Whispers] Событие: " + event));
                run(player, s, event);
                s.wait = 120;
            } else {
                String event;
                do {
                    // двойник выпадает чаще остальных
                    int i = random.nextInt(EVENTS.length + 2);
                    event = i >= EVENTS.length ? "double" : EVENTS[i];
                } while (event.equals(s.last));
                s.last = event;
                run(player, s, event);
                s.wait = between(2400, 6000);
            }
        }
    }

    private int between(int min, int max) {
        return min + random.nextInt(max - min + 1);
    }

    private void run(ServerPlayer player, Session s, String event) {
        switch (event) {
            case "whisper" -> {
                sound(player, "particle.soul_escape", behind(player, 2), 3.0f, 0.5f);
                sound(player, "entity.vex.ambient", behind(player, 2), 0.4f, 0.5f);
            }
            case "cave" -> sound(player, "ambient.cave", behind(player, 5), 1.0f, 0.7f);
            case "steps" -> {
                s.steps = 7;
                s.stepDelay = 0;
            }
            case "thud" -> {
                sound(player, "entity.zombie.attack_wooden_door", behind(player, 7), 0.6f, 0.5f);
                sound(player, "entity.warden.heartbeat", behind(player, 3), 1.0f, 0.7f);
            }
            case "behind" -> sound(player, "entity.enderman.stare", behind(player, 3), 0.5f, 0.5f);
            case "message" -> message(player, MESSAGES[random.nextInt(MESSAGES.length)]);
            case "nausea" -> message(player, "Они уже рядом");
            case "darkness" -> {
                player.addEffect(new MobEffectInstance(MobEffects.DARKNESS, 80, 0, true, false));
                sound(player, "entity.warden.nearby_closer", behind(player, 4), 0.8f, 0.6f);
            }
            case "particles" -> {
                Vec3 p = player.getEyePosition().add(player.getLookAngle().scale(3));
                player.serverLevel().sendParticles(player, ParticleTypes.SOUL, false, p.x, p.y, p.z, 6, 1.0, 0.7, 1.0, 0.02);
            }
            case "double" -> spawnGhost(player, s);
            default -> {
            }
        }
    }

    // ---------- звуки и текст (пакеты только одному игроку) ----------
    private Vec3 behind(ServerPlayer player, double distance) {
        double yaw = Math.toRadians(player.getYRot());
        return player.position().add(Math.sin(yaw) * distance, 0.5, -Math.cos(yaw) * distance);
    }

    private void sound(ServerPlayer player, String id, Vec3 p, float volume, float pitch) {
        Holder<SoundEvent> sound = Holder.direct(SoundEvent.createVariableRangeEvent(ResourceLocation.parse(id)));
        player.connection.send(new ClientboundSoundPacket(sound, SoundSource.AMBIENT,
                p.x, p.y, p.z, volume, pitch, random.nextLong()));
    }

    private void message(ServerPlayer player, String text) {
        player.connection.send(new ClientboundSetTitlesAnimationPacket(20, 50, 20));
        player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("§7§o" + text)));
        player.connection.send(new ClientboundSetTitleTextPacket(Component.literal("")));
    }

    private void tickSteps(ServerPlayer player, Session s) {
        if (s.steps <= 0 || --s.stepDelay > 0) return;
        // шаги приближаются из-за спины
        sound(player, "block.stone.step", behind(player, 1 + s.steps), 0.9f, 0.7f);
        s.steps--;
        s.stepDelay = 9;
    }

    // ---------- чёрный двойник ----------
    private boolean free(ServerLevel level, BlockPos p) {
        return level.getBlockState(p).getCollisionShape(level, p).isEmpty() && level.getFluidState(p).isEmpty();
    }

    private boolean solid(ServerLevel level, BlockPos p) {
        return !level.getBlockState(p).getCollisionShape(level, p).isEmpty();
    }

    private Vec3 findSpot(ServerPlayer player) {
        ServerLevel level = player.serverLevel();
        Vec3 best = null;
        int bestScore = -1;
        for (int attempt = 0; attempt < 60; attempt++) {
            double turn = random.nextInt(10) < 7 ? random.nextInt(91) - 45 : 180 + random.nextInt(81) - 40;
            double yaw = Math.toRadians(player.getYRot() + turn);
            double distance = between(5, 10);
            BlockPos base = BlockPos.containing(player.getX() - Math.sin(yaw) * distance, player.getY(),
                    player.getZ() + Math.cos(yaw) * distance);
            if (!level.isLoaded(base)) continue;
            for (int dy = 3; dy >= -4; dy--) {
                BlockPos p = base.above(dy);
                if (!free(level, p) || !free(level, p.above()) || !solid(level, p.below())) continue;
                Vec3 spot = Vec3.atBottomCenterOf(p);
                HitResult hit = level.clip(new ClipContext(player.getEyePosition(), spot.add(0, 1.6, 0),
                        ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
                if (hit.getType() != HitResult.Type.MISS) continue;
                // предпочитаем места у стен и деревьев
                int score = level.getMaxLocalRawBrightness(p.above()) / 3;
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    if (solid(level, p.above().relative(d))) score++;
                }
                if (score > bestScore) {
                    best = spot;
                    bestScore = score;
                }
                break;
            }
        }
        return best;
    }

    private void spawnGhost(ServerPlayer player, Session s) {
        removeGhost(player, s);
        Vec3 spot = findSpot(player);
        if (spot == null) return;
        ServerLevel level = player.serverLevel();
        // стойка не добавляется в мир: она существует только в клиенте этого игрока
        ArmorStand ghost = new ArmorStand(level, spot.x, spot.y, spot.z);
        CompoundTag tag = new CompoundTag();
        ghost.saveWithoutId(tag);
        tag.putBoolean("Invisible", true);
        tag.putBoolean("Marker", true);
        tag.putBoolean("NoBasePlate", true);
        tag.putBoolean("NoGravity", true);
        ghost.load(tag);
        ghost.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.WITHER_SKELETON_SKULL));
        ghost.setItemSlot(EquipmentSlot.CHEST, black(new ItemStack(Items.LEATHER_CHESTPLATE)));
        ghost.setItemSlot(EquipmentSlot.LEGS, black(new ItemStack(Items.LEATHER_LEGGINGS)));
        ghost.setItemSlot(EquipmentSlot.FEET, black(new ItemStack(Items.LEATHER_BOOTS)));
        face(ghost, spot, player);

        s.ghost = ghost;
        s.ghostLevel = level;
        s.mimic = s.test || random.nextInt(8) == 0;
        s.ghostTicks = s.mimic ? 200 : between(160, 300);
        s.offset = spot.subtract(player.position());
        s.history.clear();

        player.connection.send(new ClientboundAddEntityPacket(ghost.getId(), ghost.getUUID(), spot.x, spot.y, spot.z,
                ghost.getXRot(), ghost.getYRot(), ghost.getType(), 0, Vec3.ZERO, ghost.getYRot()));
        player.connection.send(new ClientboundSetEntityDataPacket(ghost.getId(), ghost.getEntityData().getNonDefaultValues()));
        player.connection.send(new ClientboundSetEquipmentPacket(ghost.getId(), List.of(
                Pair.of(EquipmentSlot.HEAD, ghost.getItemBySlot(EquipmentSlot.HEAD)),
                Pair.of(EquipmentSlot.CHEST, ghost.getItemBySlot(EquipmentSlot.CHEST)),
                Pair.of(EquipmentSlot.LEGS, ghost.getItemBySlot(EquipmentSlot.LEGS)),
                Pair.of(EquipmentSlot.FEET, ghost.getItemBySlot(EquipmentSlot.FEET)))));
    }

    private ItemStack black(ItemStack stack) {
        stack.set(DataComponents.DYED_COLOR, new DyedItemColor(0x000000, false));
        return stack;
    }

    private void face(ArmorStand ghost, Vec3 from, ServerPlayer player) {
        float yaw = (float) Math.toDegrees(Math.atan2(-(player.getX() - from.x), player.getZ() - from.z));
        ghost.moveTo(from.x, from.y, from.z, yaw, 0);
        ghost.setYHeadRot(yaw);
        ghost.setYBodyRot(yaw);
    }

    private void tickGhost(ServerPlayer player, Session s) {
        if (s.ghost == null) return;
        if (player.serverLevel() != s.ghostLevel || --s.ghostTicks <= 0
                || player.position().distanceTo(s.ghost.position()) < 3) {
            removeGhost(player, s);
            return;
        }
        Vec3 pos = s.ghost.position();
        if (s.mimic) {
            // повторяет движения игрока с задержкой в 1 секунду
            s.history.addLast(new double[]{player.getX(), player.getY(), player.getZ()});
            if (s.history.size() > 20) {
                double[] old = s.history.removeFirst();
                pos = new Vec3(old[0], old[1], old[2]).add(s.offset);
            }
        }
        face(s.ghost, pos, player);
        player.connection.send(new ClientboundTeleportEntityPacket(s.ghost));
        player.connection.send(new ClientboundRotateHeadPacket(s.ghost, (byte) (s.ghost.getYRot() * 256.0f / 360.0f)));
    }

    private void removeGhost(ServerPlayer player, Session s) {
        if (s.ghost == null) return;
        player.connection.send(new ClientboundRemoveEntitiesPacket(s.ghost.getId()));
        s.ghost = null;
        s.history.clear();
    }
}
