import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.UUID;

/**
 * Lightweight raw-TCP Minecraft 26.4.1 (protocol 779) client for live dataset collection
 * and end-to-end verification against Paper 26.4.1 and Fabric 26.4.1 servers.
 *
 * Packet IDs and wire layouts are derived directly from minecraft-merged-deobf-26.4.1.jar
 * in the local Gradle cache (LoginProtocols, ConfigurationProtocols, GameProtocols).
 *
 * Usage:
 *   java RawTcpMcClient <host> <port> <username> <scenario> <durationSeconds> [pingJitterMs]
 * Scenarios:
 *   Legit: legit_walk | legit_jitter | legit_flicks | legit_mine | legit_pvp_swap |
 *          legit_jump_sprint | legit_pvp_strafe | legit_kb_arc | legit_scaffold_build |
 *          legit_eat_slow | legit_high_sens_flicks | legit_low_sens_track | legit_mixed_survival
 *   Cheat: cheat_snap | cheat_path | cheat_fastbreak | cheat_timer | cheat_fly_hover |
 *          cheat_nofall | cheat_baritone | cheat_attrswap | cheat_elytra_bob |
 *          cheat_blink_drop | cheat_killaura_strafe | cheat_noslow_sprint |
 *          cheat_scaffold_snap | cheat_smooth_aim | cheat_velocity_ignore | cheat_subtle_timer
 */
public final class RawTcpMcClient {
    private static final int PROTOCOL_VERSION = 779;

    // Login state IDs
    private static final int SB_HELLO = 0x00;
    private static final int SB_LOGIN_ACK = 0x03;
    private static final int SB_OPTIONS_APPLIED = 0x05;
    private static final int CB_LOGIN_DISCONNECT = 0x00;
    private static final int CB_LOGIN_FINISHED = 0x02;
    private static final int CB_APPLY_OPTIONS = 0x06;

    // Config state IDs
    private static final int SB_CFG_FINISH = 0x03;
    private static final int SB_CFG_KEEP_ALIVE = 0x04;
    private static final int SB_CFG_PONG = 0x05;
    private static final int SB_CFG_KNOWN_PACKS = 0x07;
    private static final int CB_CFG_DISCONNECT = 0x02;
    private static final int CB_CFG_FINISH = 0x03;
    private static final int CB_CFG_KEEP_ALIVE = 0x04;
    private static final int CB_CFG_PING = 0x05;
    private static final int CB_CFG_KNOWN_PACKS = 0x0F;

    // Play state IDs
    private static final int SB_ACCEPT_TP = 0x00;
    private static final int SB_ATTACK = 0x01;
    private static final int SB_CHUNK_BATCH_RECEIVED = 0x0B;
    private static final int SB_CLIENT_TICK_END = 0x0D;
    private static final int SB_PLAY_KEEP_ALIVE = 0x1C;
    private static final int SB_MOVE_POS_ROT = 0x1F;
    private static final int SB_PLAYER_ACTION = 0x29;
    private static final int SB_PLAYER_LOADED = 0x2C;
    private static final int SB_PLAY_PONG = 0x2D;
    private static final int SB_SET_CARRIED_ITEM = 0x36;
    private static final int SB_USE_ITEM_ON = 0x42;
    private static final int SB_USE_ITEM = 0x43;

    private static final int CB_ADD_ENTITY = 0x01;
    private static final int CB_ADD_ENTITY_MOTION = 0x02;
    private static final int CB_CHUNK_BATCH_FINISHED = 0x0C;
    private static final int CB_PLAY_DISCONNECT = 0x21;
    private static final int CB_PLAY_KEEP_ALIVE = 0x2E;
    private static final int CB_LOGIN = 0x33;
    private static final int CB_PLAY_PING = 0x3F;
    private static final int CB_PLAYER_POSITION = 0x4A;
    private static final int CB_SET_ENTITY_MOTION = 0x68;

    private volatile boolean running = true;
    private volatile boolean inPlay = false;
    private volatile boolean hasSpawnPos = false;
    private volatile int selfEntityId = -1;
    private volatile int targetEntityId = 99999;
    private volatile int kbPacketsReceived = 0;
    private volatile double x = 0, y = 64, z = 0;
    private volatile float yaw = 0, pitch = 0;
    private int movePacketsSent = 0;
    private int teleportsAccepted = 0;
    private String disconnectReason = null;

    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.err.println("Usage: RawTcpMcClient <host> <port> <username> <scenario> <durationSec> [jitterMs]");
            System.exit(2);
        }
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String user = args[2];
        String scenario = args[3];
        int durationSec = Integer.parseInt(args[4]);
        int jitterMs = args.length >= 6 ? Integer.parseInt(args[5]) : 0;
        String targetUser = args.length >= 7 ? args[6] : null;

        new RawTcpMcClient().run(host, port, user, scenario, durationSec, jitterMs, targetUser);
    }

    private void run(String host, int port, String user, String scenario, int durationSec, int jitterMs, String targetUser) throws Exception {
        UUID offlineUuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + user).getBytes(StandardCharsets.UTF_8));
        UUID targetUuid = targetUser != null
            ? UUID.nameUUIDFromBytes(("OfflinePlayer:" + targetUser).getBytes(StandardCharsets.UTF_8))
            : null;
        Random rng = new Random(user.hashCode() * 31L + scenario.hashCode());

        try (Socket sock = new Socket(host, port)) {
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(30_000);
            DataInputStream in = new DataInputStream(sock.getInputStream());
            DataOutputStream out = new DataOutputStream(sock.getOutputStream());
            Object writeLock = new Object();

            // 1. Handshake (C->S 0x00, intent=2 LOGIN)
            ByteArrayOutputStream hs = new ByteArrayOutputStream();
            writeVarInt(hs, 0x00);
            writeVarInt(hs, PROTOCOL_VERSION);
            writeString(hs, host);
            hs.write((port >> 8) & 0xFF);
            hs.write(port & 0xFF);
            writeVarInt(hs, 2); // LOGIN
            sendPacket(out, writeLock, hs.toByteArray());

            // 2. Login Start (ServerboundHelloPacket)
            ByteArrayOutputStream hello = new ByteArrayOutputStream();
            writeVarInt(hello, SB_HELLO);
            writeString(hello, user);
            writeUuid(hello, offlineUuid);
            sendPacket(out, writeLock, hello.toByteArray());

            // Reader loop in Login -> Config -> Play
            int state = 1; // 1=login, 2=config, 3=play
            long deadline = System.currentTimeMillis() + durationSec * 1000L;
            Thread simThread = null;

            while (running && System.currentTimeMillis() < deadline) {
                int len;
                try {
                    len = readVarInt(in);
                } catch (EOFException e) {
                    System.out.println("[" + user + "] EOF from server (disconnect=" + disconnectReason + ")");
                    break;
                }
                if (len <= 0 || len > 8 * 1024 * 1024) {
                    throw new IOException("Invalid packet length: " + len);
                }
                byte[] buf = in.readNBytes(len);
                int[] pos = {0};
                int id = readVarInt(buf, pos);

                if (state == 1) {
                    if (id == CB_LOGIN_DISCONNECT) {
                        disconnectReason = readString(buf, pos);
                        System.out.println("[" + user + "] Login disconnect: " + disconnectReason);
                        break;
                    } else if (id == CB_APPLY_OPTIONS) {
                        ByteArrayOutputStream ack = new ByteArrayOutputStream();
                        writeVarInt(ack, SB_OPTIONS_APPLIED);
                        sendPacket(out, writeLock, ack.toByteArray());
                    } else if (id == CB_LOGIN_FINISHED) {
                        ByteArrayOutputStream ack = new ByteArrayOutputStream();
                        writeVarInt(ack, SB_LOGIN_ACK);
                        sendPacket(out, writeLock, ack.toByteArray());
                        state = 2;
                        System.out.println("[" + user + "] Entered CONFIG state");
                    }
                } else if (state == 2) {
                    if (id == CB_CFG_DISCONNECT) {
                        disconnectReason = "config_disconnect";
                        System.out.println("[" + user + "] Config disconnect");
                        break;
                    } else if (id == CB_CFG_KEEP_ALIVE) {
                        long ka = readLong(buf, pos);
                        ByteArrayOutputStream p = new ByteArrayOutputStream();
                        writeVarInt(p, SB_CFG_KEEP_ALIVE);
                        writeLong(p, ka);
                        sendPacket(out, writeLock, p.toByteArray());
                    } else if (id == CB_CFG_PING) {
                        int pid = readInt(buf, pos);
                        ByteArrayOutputStream p = new ByteArrayOutputStream();
                        writeVarInt(p, SB_CFG_PONG);
                        writeInt(p, pid);
                        sendPacket(out, writeLock, p.toByteArray());
                    } else if (id == CB_CFG_KNOWN_PACKS) {
                        ByteArrayOutputStream p = new ByteArrayOutputStream();
                        writeVarInt(p, SB_CFG_KNOWN_PACKS);
                        writeVarInt(p, 0); // empty list
                        sendPacket(out, writeLock, p.toByteArray());
                    } else if (id == CB_CFG_FINISH) {
                        ByteArrayOutputStream p = new ByteArrayOutputStream();
                        writeVarInt(p, SB_CFG_FINISH);
                        sendPacket(out, writeLock, p.toByteArray());
                        state = 3;
                        inPlay = true;
                        System.out.println("[" + user + "] Entered PLAY state (" + scenario + ", jitter=" + jitterMs + "ms)");
                    }
                } else if (state == 3) {
                    if (id == CB_PLAY_DISCONNECT) {
                        disconnectReason = "play_disconnect";
                        System.out.println("[" + user + "] Disconnected during PLAY!");
                        break;
                    } else if (id == CB_PLAY_KEEP_ALIVE) {
                        long ka = readLong(buf, pos);
                        int delay = jitterMs > 0 ? rng.nextInt(jitterMs + 1) : 0;
                        Thread.ofVirtual().start(() -> {
                            try {
                                if (delay > 0) Thread.sleep(delay);
                                ByteArrayOutputStream p = new ByteArrayOutputStream();
                                writeVarInt(p, SB_PLAY_KEEP_ALIVE);
                                writeLong(p, ka);
                                sendPacket(out, writeLock, p.toByteArray());
                            } catch (Exception ignored) {}
                        });
                    } else if (id == CB_PLAY_PING) {
                        int pid = readInt(buf, pos);
                        ByteArrayOutputStream p = new ByteArrayOutputStream();
                        writeVarInt(p, SB_PLAY_PONG);
                        writeInt(p, pid);
                        sendPacket(out, writeLock, p.toByteArray());
                    } else if (id == CB_LOGIN) {
                        if (buf.length - pos[0] >= 4) {
                            selfEntityId = readInt(buf, pos);
                        }
                    } else if (id == CB_ADD_ENTITY) {
                        int eid = readVarInt(buf, pos);
                        if (buf.length - pos[0] >= 16) {
                            long msb = readLong(buf, pos);
                            long lsb = readLong(buf, pos);
                            UUID eu = new UUID(msb, lsb);
                            if (targetUuid != null && targetUuid.equals(eu)) {
                                targetEntityId = eid;
                                System.out.println("[" + user + "] Locked real targetEntityId=" + eid + " (" + targetUser + ")");
                            }
                        }
                    } else if (id == CB_SET_ENTITY_MOTION || id == CB_ADD_ENTITY_MOTION) {
                        int eid = readVarInt(buf, pos);
                        if (eid == selfEntityId) {
                            kbPacketsReceived++;
                        }
                    } else if (id == CB_CHUNK_BATCH_FINISHED) {
                        ByteArrayOutputStream p = new ByteArrayOutputStream();
                        writeVarInt(p, SB_CHUNK_BATCH_RECEIVED);
                        writeFloat(p, 20.0f);
                        sendPacket(out, writeLock, p.toByteArray());
                    } else if (id == CB_PLAYER_POSITION) {
                        int tpId = readVarInt(buf, pos);
                        double px = readDouble(buf, pos);
                        double py = readDouble(buf, pos);
                        double pz = readDouble(buf, pos);
                        readDouble(buf, pos); // vx
                        readDouble(buf, pos); // vy
                        readDouble(buf, pos); // vz
                        float pYaw = readFloat(buf, pos);
                        float pPitch = readFloat(buf, pos);
                        int rel = readInt(buf, pos);

                        if ((rel & 1) == 0) x = px; else x += px;
                        if ((rel & 2) == 0) y = py; else y += py;
                        if ((rel & 4) == 0) z = pz; else z += pz;
                        if ((rel & 8) == 0) yaw = pYaw; else yaw += pYaw;
                        if ((rel & 16) == 0) pitch = pPitch; else pitch += pPitch;
                        System.out.println("[" + user + "] TP#" + tpId + " len=" + buf.length + " pos=(" + x + "," + y + "," + z + ") rot=(" + yaw + "," + pitch + ") rel=" + rel);

                        ByteArrayOutputStream tp = new ByteArrayOutputStream();
                        writeVarInt(tp, SB_ACCEPT_TP);
                        writeVarInt(tp, tpId);
                        writeDouble(tp, x);
                        writeDouble(tp, y);
                        writeDouble(tp, z);
                        writeFloat(tp, yaw);
                        writeFloat(tp, pitch);
                        sendPacket(out, writeLock, tp.toByteArray());
                        teleportsAccepted++;

                    if (!hasSpawnPos) {
                        hasSpawnPos = true;
                        ByteArrayOutputStream loaded = new ByteArrayOutputStream();
                        writeVarInt(loaded, SB_PLAYER_LOADED);
                        sendPacket(out, writeLock, loaded.toByteArray());

                        simThread = Thread.ofPlatform().daemon().start(() ->
                            runScenario(out, writeLock, scenario, deadline, jitterMs, rng)
                        );
                    }
                    }
                }
            }

            running = false;
            if (simThread != null) simThread.join(1000);
            System.out.println("[" + user + "] Finished scenario=" + scenario
                + " moves=" + movePacketsSent + " tps=" + teleportsAccepted
                + " kb=" + kbPacketsReceived + " targetEid=" + targetEntityId
                + " disconnect=" + disconnectReason);
        }
    }

    private void runScenario(
        DataOutputStream out, Object lock, String scenario,
        long deadline, int jitterMs, Random rng
    ) {
        final float sens = 0.15f;
        int tick = 0;
        double heading = 0.0;
        double baseY = y;
        double vy = 0.0;
        int airTick = -1;
        int strafeDir = 1;
        int lastKbSeen = 0;
        while (running && System.currentTimeMillis() < deadline) {
            try {
                long sleepMs = 50L;
                double step = 0.21;
                float dyaw = 0f, dpitch = 0f;
                boolean onGround = true;

                switch (scenario) {
                    case "legit_walk" -> {
                        heading += rng.nextGaussian() * 0.05;
                        step = 0.18 + rng.nextDouble() * 0.05;
                        dyaw = Math.round(rng.nextGaussian() * 4.0) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 2.0) * sens;
                        if (tick % 45 == 0) sendSlot(out, lock, tick % 9);
                    }
                    case "legit_jitter" -> {
                        heading += rng.nextGaussian() * 0.06;
                        step = 0.20 + rng.nextDouble() * 0.06;
                        dyaw = Math.round(rng.nextGaussian() * 6.0) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 3.0) * sens;
                        // Simulate realistic 50-250ms network jitter bursts
                        if (tick % 12 == 0) {
                            sleepMs = 50L + rng.nextInt(Math.max(1, jitterMs));
                        } else if (tick % 12 == 1) {
                            sleepMs = 15L;
                        }
                    }
                    case "legit_flicks" -> {
                        heading += rng.nextGaussian() * 0.05;
                        step = 0.20;
                        if (tick % 15 == 0) {
                            int counts = (rng.nextBoolean() ? 1 : -1) * (120 + rng.nextInt(200));
                            dyaw = counts * sens;
                            dpitch = Math.round((rng.nextDouble() - 0.5) * 60.0) * sens;
                        } else if (tick % 15 == 1) {
                            dyaw = Math.round(rng.nextGaussian() * 12.0) * sens;
                        } else {
                            dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                        }
                    }
                    case "legit_mine" -> {
                        step = 0.02;
                        dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 2.0) * sens;
                        int bx = (int) Math.floor(x) + 1;
                        int by = (int) Math.floor(y);
                        int bz = (int) Math.floor(z);
                        if (tick % 20 == 0) sendAction(out, lock, 0, bx, by, bz); // START_DESTROY_BLOCK (0)
                        if (tick % 20 == 18) sendAction(out, lock, 3, bx, by, bz); // STOP_DESTROY_BLOCK (3 in 26.4.1!)
                    }
                    case "cheat_snap" -> {
                        // Unnatural off-GCD rotation snaps every 10 ticks
                        step = 0.24;
                        if (tick % 10 == 0) {
                            dyaw = (rng.nextBoolean() ? 1f : -1f) * (72.317f + rng.nextFloat() * 48.13f);
                            dpitch = 21.473f * (rng.nextBoolean() ? 1f : -1f);
                        } else {
                            dyaw = 0.137f;
                            dpitch = -0.071f;
                        }
                    }
                    case "cheat_path" -> {
                        // Robotic constant speed + exact off-GCD linear yaw sweep + 90-degree snaps
                        step = 0.25;
                        int phase = tick % 30;
                        if (phase < 10) {
                            dyaw = 7.333f;
                        } else if (phase == 10) {
                            dyaw = 90.0f;
                        } else {
                            dyaw = 0f;
                        }
                        dpitch = 0f;
                    }
                    case "cheat_fastbreak" -> {
                        // Impossible break-cadence automation (START/STOP 1 tick apart on solid stone below feet)
                        step = 0.01;
                        int bx = (int) Math.floor(x) + ((tick / 2) % 3) - 1;
                        int by = (int) Math.floor(y) - 1;
                        int bz = (int) Math.floor(z) + 1;
                        if (tick % 2 == 0) {
                            dyaw = (rng.nextFloat() - 0.5f) * 90f;
                            sendAction(out, lock, 0, bx, by, bz); // START_DESTROY_BLOCK (0)
                        } else {
                            sendAction(out, lock, 3, bx, by, bz); // STOP_DESTROY_BLOCK (3 in 26.4.1!)
                        }
                    }
                    case "cheat_timer" -> {
                        // Sustained 1.45x timer/speed drift
                        sleepMs = 34L;
                        step = 0.48;
                        dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                    }
                    case "cheat_fly_hover" -> {
                        // Lift 4 blocks off ground then hover mid-air without elytra/levitation
                        step = 0.08;
                        onGround = false;
                        if (tick == 1) y += 1.0;
                        else if (tick == 2) y += 1.0;
                        else if (tick == 3) y += 1.0;
                        else if (tick == 4) y += 1.0;
                        dyaw = Math.round(rng.nextGaussian() * 2.0) * sens;
                    }
                    case "cheat_nofall" -> {
                        // Climb smoothly then continuously drop while spoofing onGround=true
                        step = 0.02;
                        onGround = true;
                        int ph = tick % 40;
                        if (tick < 10) {
                            step = 0.0;
                        } else if (ph < 16) {
                            y += 0.45;
                        } else {
                            y -= 0.35;
                        }
                        dyaw = Math.round(rng.nextGaussian() * 1.5) * sens;
                    }
                    case "cheat_baritone" -> {
                        // Snap to voxel center (0.5), exact cardinal yaw 0.0, pitch locked 0.0, constant speed
                        heading = Math.PI / 2.0; // +Z direction
                        x = Math.floor(x) + 0.5;
                        yaw = 0.0f;
                        pitch = 0.0f;
                        step = 0.22;
                        dyaw = 0.0f;
                        dpitch = 0.0f;
                    }
                    case "cheat_attrswap" -> {
                        // Automated attribute-swap packet sandwich: slot(4) -> attack -> slot(0) within <2ms
                        step = 0.22;
                        dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 1.5) * sens;
                        if (tick == 0) {
                            sendSlot(out, lock, 0);
                        } else if (tick % 10 == 0) {
                            sendSlot(out, lock, 4);
                            sendAttack(out, lock, 99999);
                            sendSlot(out, lock, 0);
                        }
                    }
                    case "legit_pvp_swap" -> {
                        // Manual human hotbar swap (100-200ms round-trip around attack)
                        step = 0.21;
                        dyaw = Math.round(rng.nextGaussian() * 5.0) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 2.5) * sens;
                        int phase = tick % 14;
                        if (phase == 0) sendSlot(out, lock, 4);
                        else if (phase == 1) sendAttack(out, lock, 99999);
                        else if (phase == 3 + rng.nextInt(3)) sendSlot(out, lock, 0);
                    }
                    case "legit_jump_sprint" -> {
                        // Vanilla ballistic sprint-jump arcs with realistic GCD look drift
                        heading += rng.nextGaussian() * 0.04;
                        dyaw = Math.round(rng.nextGaussian() * 4.5) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 2.0) * sens;
                        if (airTick < 0) {
                            step = 0.26 + rng.nextDouble() * 0.03;
                            if (tick % 16 == 0) {
                                airTick = 0;
                                vy = 0.42;
                                y += vy;
                                onGround = false;
                            }
                        } else {
                            step = 0.29 + rng.nextDouble() * 0.04;
                            vy = (vy - 0.08) * 0.98;
                            y += vy;
                            airTick++;
                            if (y <= baseY) {
                                y = baseY;
                                vy = 0.0;
                                airTick = -1;
                                onGround = true;
                            } else {
                                onGround = false;
                            }
                        }
                    }
                    case "legit_pvp_strafe" -> {
                        // Realistic human PvP strafing, sprint-resets, attack cadence, and overshoot recovery
                        if (tick % (10 + rng.nextInt(9)) == 0) strafeDir = -strafeDir;
                        heading += strafeDir * (0.14 + rng.nextDouble() * 0.06);
                        step = 0.23 + rng.nextDouble() * 0.06;
                        dyaw = Math.round((strafeDir * -6.0 + rng.nextGaussian() * 5.0)) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 2.8) * sens;
                        if (airTick < 0 && tick % 24 == 5) {
                            airTick = 0;
                            vy = 0.42;
                            y += vy;
                            onGround = false;
                        } else if (airTick >= 0) {
                            vy = (vy - 0.08) * 0.98;
                            y += vy;
                            airTick++;
                            if (y <= baseY) {
                                y = baseY;
                                vy = 0.0;
                                airTick = -1;
                                onGround = true;
                            } else {
                                onGround = false;
                            }
                        }
                        if (tick % 11 == 0 || tick % 17 == 3) {
                            sendAttack(out, lock, 99999);
                        }
                    }
                    case "legit_kb_arc" -> {
                        // Periodic natural combat knockback arcs (0.36-0.42 lift + drag decay)
                        heading += rng.nextGaussian() * 0.05;
                        dyaw = Math.round(rng.nextGaussian() * 4.5) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 2.2) * sens;
                        if (airTick < 0) {
                            step = 0.21 + rng.nextDouble() * 0.04;
                            if (tick % 28 == 10) {
                                airTick = 0;
                                vy = 0.36 + rng.nextDouble() * 0.06;
                                y += vy;
                                step = 0.38;
                                onGround = false;
                            }
                        } else {
                            step = Math.max(0.14, 0.38 * Math.pow(0.91, airTick));
                            vy = (vy - 0.08) * 0.98;
                            y += vy;
                            airTick++;
                            if (y <= baseY) {
                                y = baseY;
                                vy = 0.0;
                                airTick = -1;
                                onGround = true;
                            } else {
                                onGround = false;
                            }
                        }
                    }
                    case "legit_scaffold_build" -> {
                        // Slow legitimate sneak-bridging rhythm with block-place snaps
                        step = 0.08 + rng.nextDouble() * 0.03;
                        int ph = tick % 14;
                        if (ph == 0) {
                            dpitch = Math.round(rng.nextGaussian() * 3.0) * sens;
                            dyaw = Math.round(rng.nextGaussian() * 4.0) * sens;
                            sendUseItemOn(out, lock, (int) Math.floor(x), (int) Math.floor(y) - 1, (int) Math.floor(z));
                        } else {
                            dyaw = Math.round(rng.nextGaussian() * 2.0) * sens;
                            dpitch = Math.round(rng.nextGaussian() * 1.5) * sens;
                        }
                    }
                    case "legit_eat_slow" -> {
                        // Legitimate slowed ground speed while eating/blocking
                        heading += rng.nextGaussian() * 0.04;
                        step = 0.07 + rng.nextDouble() * 0.03;
                        dyaw = Math.round(rng.nextGaussian() * 3.5) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 1.8) * sens;
                        if (tick % 40 == 0) {
                            sendUseItem(out, lock, 0, yaw, pitch);
                        }
                    }
                    case "legit_high_sens_flicks" -> {
                        // High-sensitivity (150% MC sens) legitimate chaotic mouse flicks & turns
                        final float hiSens = 0.65f;
                        heading += rng.nextGaussian() * 0.09;
                        step = 0.22 + rng.nextDouble() * 0.04;
                        if (tick % 12 == 0) {
                            dyaw = ((rng.nextBoolean() ? 1 : -1) * (15 + rng.nextInt(45))) * hiSens;
                            dpitch = Math.round((rng.nextDouble() - 0.5) * 14.0) * hiSens;
                        } else {
                            dyaw = Math.round(rng.nextGaussian() * 4.0) * hiSens;
                            dpitch = Math.round(rng.nextGaussian() * 2.0) * hiSens;
                        }
                    }
                    case "legit_low_sens_track" -> {
                        // Ultra-low sensitivity (~12% MC sens) smooth human tracking
                        final float loSens = 0.03f;
                        heading += rng.nextGaussian() * 0.03;
                        step = 0.20 + rng.nextDouble() * 0.04;
                        dyaw = Math.round(rng.nextGaussian() * 18.0) * loSens;
                        dpitch = Math.round(rng.nextGaussian() * 8.0) * loSens;
                    }
                    case "legit_mixed_survival" -> {
                        // Cycles through walk, sprint-jump, mine, slot swap, and slow eat.
                        // Finish any in-progress jump arc before switching away from mode 1 so y never freezes mid-air.
                        int mode = airTick >= 0 ? 1 : (tick / 60) % 4;
                        if (mode == 0) {
                            heading += rng.nextGaussian() * 0.05;
                            step = 0.20 + rng.nextDouble() * 0.05;
                            dyaw = Math.round(rng.nextGaussian() * 4.0) * sens;
                            dpitch = Math.round(rng.nextGaussian() * 2.0) * sens;
                            if (tick % 30 == 0) sendSlot(out, lock, rng.nextInt(9));
                        } else if (mode == 1) {
                            step = 0.25;
                            if (airTick < 0 && tick % 18 == 0) {
                                airTick = 0; vy = 0.42; y += vy; onGround = false;
                            } else if (airTick >= 0) {
                                vy = (vy - 0.08) * 0.98; y += vy; airTick++;
                                if (y <= baseY) { y = baseY; vy = 0.0; airTick = -1; onGround = true; } else onGround = false;
                            }
                            dyaw = Math.round(rng.nextGaussian() * 5.0) * sens;
                        } else if (mode == 2) {
                            step = 0.04;
                            dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                            int bx = (int) Math.floor(x) + 1;
                            int by = (int) Math.floor(y);
                            int bz = (int) Math.floor(z);
                            if (tick % 20 == 0) sendAction(out, lock, 0, bx, by, bz);
                            if (tick % 20 == 18) sendAction(out, lock, 3, bx, by, bz);
                        } else {
                            step = 0.08;
                            dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                            if (tick % 40 == 0) sendUseItem(out, lock, 0, yaw, pitch);
                        }
                    }
                    case "cheat_elytra_bob" -> {
                        // Subtle +/-0.025 sinusoidal hover bobbing while airborne
                        step = 0.72;
                        onGround = false;
                        if (tick < 6) {
                            y += 1.0;
                        } else {
                            y += Math.sin(tick * 0.9) * 0.025;
                        }
                        dyaw = Math.round(rng.nextGaussian() * 2.0) * sens;
                    }
                    case "cheat_blink_drop" -> {
                        // Stall packets briefly then emit >6-block vertical/horizontal blink jumps
                        if (tick % 25 < 4) {
                            sleepMs = 50L;
                            step = 0.0;
                            onGround = false;
                            if (tick % 25 == 0) y += 3.0;
                        } else if (tick % 25 == 4) {
                            step = 6.5;
                            y = baseY;
                            onGround = true;
                        } else {
                            step = 0.25;
                        }
                        dyaw = Math.round(rng.nextGaussian() * 2.0) * sens;
                    }
                    case "cheat_killaura_strafe" -> {
                        // Rhythmic lock-on strafing + attacks every 9 ticks with off-GCD drift
                        strafeDir = (tick / 12) % 2 == 0 ? 1 : -1;
                        heading += strafeDir * 0.16;
                        step = 0.27;
                        dyaw = strafeDir * 9.317f;
                        dpitch = 1.473f * (float) Math.sin(tick * 0.4);
                        if (tick % 9 == 0) {
                            sendAttack(out, lock, 99999);
                        }
                    }
                    case "cheat_noslow_sprint" -> {
                        // Full sprint speed while repeatedly sending item-use packets
                        heading += rng.nextGaussian() * 0.04;
                        step = 0.28 + rng.nextDouble() * 0.02;
                        dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                        if (tick % 12 == 0) {
                            sendUseItem(out, lock, 0, yaw, pitch);
                        }
                    }
                    case "cheat_scaffold_snap" -> {
                        // Fast bridging with instant 180-degree snaps and block placements
                        step = 0.26;
                        if (tick % 5 == 0) {
                            dyaw = (tick % 10 == 0) ? 180.0f : -180.0f;
                            pitch = 78.4f;
                            sendUseItemOn(out, lock, (int) Math.floor(x), (int) Math.floor(y) - 1, (int) Math.floor(z));
                        } else {
                            dyaw = 0f;
                            dpitch = 0f;
                        }
                    }
                    case "cheat_smooth_aim" -> {
                        // Smooth sinusoidal off-GCD aimbot lock-on
                        heading += rng.nextGaussian() * 0.04;
                        step = 0.24;
                        dyaw = 6.23f * (float) Math.sin(tick / 3.0);
                        dpitch = 2.11f * (float) Math.cos(tick / 4.0);
                        if (tick % 10 == 0) {
                            sendAttack(out, lock, 99999);
                        }
                    }
                    case "cheat_velocity_ignore" -> {
                        // Ignores velocity packets and stays pinned on exact ground trajectory
                        step = 0.02;
                        onGround = true;
                        dyaw = Math.round(rng.nextGaussian() * 2.0) * sens;
                    }
                    case "cheat_subtle_timer" -> {
                        // Mild 1.13x timer drift (harder than blatant 1.45x cheat_timer)
                        sleepMs = 44L;
                        step = 0.28;
                        dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                    }
                    case "legit_duel_kb" -> {
                        // Stands in duel range, attacks real opponent entity, and responds cleanly to real KB packets
                        dyaw = Math.round(rng.nextGaussian() * 3.5) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 1.8) * sens;
                        if (kbPacketsReceived > lastKbSeen && airTick < 0) {
                            lastKbSeen = kbPacketsReceived;
                            airTick = 0;
                            vy = 0.36;
                            y += vy;
                            step = 0.30;
                            onGround = false;
                        } else if (airTick >= 0) {
                            step = Math.max(0.06, 0.30 * Math.pow(0.91, airTick));
                            vy = (vy - 0.08) * 0.98;
                            y += vy;
                            airTick++;
                            if (y <= baseY) {
                                y = baseY; vy = 0.0; airTick = -1; onGround = true;
                            } else {
                                onGround = false;
                            }
                        } else {
                            step = 0.0;
                            onGround = true;
                        }
                        if (tick % 12 == 0) {
                            sendAttack(out, lock, targetEntityId);
                        }
                    }
                    case "cheat_velocity_real" -> {
                        // Receives REAL server knockback packets from a sparring bot and refuses to move
                        step = 0.0;
                        onGround = true;
                        dyaw = Math.round(rng.nextGaussian() * 2.0) * sens;
                        if (tick % 14 == 0) {
                            sendAttack(out, lock, targetEntityId);
                        }
                    }
                    case "cheat_killaura_real" -> {
                        // Attacks REAL targetEntityId with rhythmic cadence and off-GCD rotation drift
                        step = 0.0;
                        onGround = true;
                        strafeDir = (tick / 10) % 2 == 0 ? 1 : -1;
                        dyaw = strafeDir * 14.317f;
                        dpitch = 2.473f * (float) Math.sin(tick * 0.45);
                        if (tick % 9 == 0) {
                            sendAttack(out, lock, targetEntityId);
                        }
                    }
                    case "cheat_smooth_aim_real" -> {
                        // Smooth sinusoidal off-GCD aimbot attacking REAL targetEntityId
                        step = 0.0;
                        onGround = true;
                        dyaw = 7.23f * (float) Math.sin(tick / 3.0);
                        dpitch = 2.11f * (float) Math.cos(tick / 4.0);
                        if (tick % 10 == 0) {
                            sendAttack(out, lock, targetEntityId);
                        }
                    }
                    case "legit_real_eat" -> {
                        // Holds real food given by server, eats slowly (0.07 b/t)
                        heading += rng.nextGaussian() * 0.04;
                        step = 0.06 + rng.nextDouble() * 0.025;
                        dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                        dpitch = Math.round(rng.nextGaussian() * 1.5) * sens;
                        if (tick % 32 == 0) {
                            sendUseItem(out, lock, 0, yaw, pitch);
                        }
                    }
                    case "cheat_real_noslow" -> {
                        // Holds real food given by server, sprints full speed (0.28 b/t) while eating!
                        heading += rng.nextGaussian() * 0.04;
                        step = 0.28 + rng.nextDouble() * 0.02;
                        dyaw = Math.round(rng.nextGaussian() * 3.0) * sens;
                        if (tick % 32 == 0) {
                            sendUseItem(out, lock, 0, yaw, pitch);
                        }
                    }
                    case "sparring_dummy" -> {
                        // Stands in place and hits its paired target every 16 ticks to deliver real KB
                        step = 0.0;
                        onGround = true;
                        if (tick % 16 == 0) {
                            sendAttack(out, lock, targetEntityId);
                        }
                    }
                }

                x += Math.cos(heading) * step;
                z += Math.sin(heading) * step;
                yaw = wrap(yaw + dyaw);
                pitch = Math.max(-90f, Math.min(90f, pitch + dpitch));

                sendMovePosRot(out, lock, x, y, z, yaw, pitch, onGround);
                ByteArrayOutputStream tickEnd = new ByteArrayOutputStream();
                writeVarInt(tickEnd, SB_CLIENT_TICK_END);
                sendPacket(out, lock, tickEnd.toByteArray());
                movePacketsSent++;
                tick++;
                Thread.sleep(sleepMs);
            } catch (Exception e) {
                break;
            }
        }
    }

    private static void sendMovePosRot(DataOutputStream out, Object lock, double x, double y, double z, float yaw, float pitch, boolean onGround) throws IOException {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        writeVarInt(p, SB_MOVE_POS_ROT);
        writeDouble(p, x);
        writeDouble(p, y);
        writeDouble(p, z);
        writeFloat(p, yaw);
        writeFloat(p, pitch);
        p.write(onGround ? 0x01 : 0x00); // flags: bit0=onGround, bit1=horizontalCollision
        sendPacket(out, lock, p.toByteArray());
    }

    private static void sendAction(DataOutputStream out, Object lock, int action, int bx, int by, int bz) throws IOException {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        writeVarInt(p, SB_PLAYER_ACTION);
        writeVarInt(p, action);
        long packed = (((long) (bx & 0x3FFFFFF)) << 38) | (((long) (bz & 0x3FFFFFF)) << 12) | ((long) (by & 0xFFF));
        writeLong(p, packed);
        p.write(1); // Direction.UP = 1
        writeVarInt(p, 0); // sequence
        sendPacket(out, lock, p.toByteArray());
    }

    private static void sendAttack(DataOutputStream out, Object lock, int entityId) throws IOException {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        writeVarInt(p, SB_ATTACK);
        writeVarInt(p, entityId);
        sendPacket(out, lock, p.toByteArray());
    }

    private static void sendSlot(DataOutputStream out, Object lock, int slot) throws IOException {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        writeVarInt(p, SB_SET_CARRIED_ITEM);
        p.write((slot >> 8) & 0xFF);
        p.write(slot & 0xFF);
        sendPacket(out, lock, p.toByteArray());
    }

    private static void sendUseItemOn(DataOutputStream out, Object lock, int bx, int by, int bz) throws IOException {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        writeVarInt(p, SB_USE_ITEM_ON);
        writeVarInt(p, 0); // MAIN_HAND
        long packed = (((long) (bx & 0x3FFFFFF)) << 38) | (((long) (bz & 0x3FFFFFF)) << 12) | ((long) (by & 0xFFF));
        writeLong(p, packed);
        writeVarInt(p, 1); // Direction.UP
        writeFloat(p, 0.5f);
        writeFloat(p, 1.0f);
        writeFloat(p, 0.5f);
        p.write(0); // inside = false
        p.write(0); // worldBorderHit = false
        writeVarInt(p, 0); // sequence
        sendPacket(out, lock, p.toByteArray());
    }

    private static void sendUseItem(DataOutputStream out, Object lock, int hand, float yRot, float xRot) throws IOException {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        writeVarInt(p, SB_USE_ITEM);
        writeVarInt(p, hand);
        writeVarInt(p, 0); // sequence
        writeFloat(p, yRot);
        writeFloat(p, xRot);
        sendPacket(out, lock, p.toByteArray());
    }

    private static float wrap(float d) {
        d %= 360f;
        if (d > 180f) d -= 360f;
        if (d < -180f) d += 360f;
        return d;
    }

    private static void sendPacket(DataOutputStream out, Object lock, byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        writeVarInt(frame, payload.length);
        frame.write(payload);
        byte[] bytes = frame.toByteArray();
        synchronized (lock) {
            out.write(bytes);
            out.flush();
        }
    }

    private static void writeVarInt(ByteArrayOutputStream out, int v) {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    private static int readVarInt(DataInputStream in) throws IOException {
        int val = 0, shift = 0;
        while (true) {
            int b = in.readUnsignedByte();
            val |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return val;
            shift += 7;
            if (shift > 35) throw new IOException("VarInt too big");
        }
    }

    private static int readVarInt(byte[] buf, int[] pos) {
        int val = 0, shift = 0;
        while (pos[0] < buf.length) {
            int b = buf[pos[0]++] & 0xFF;
            val |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return val;
            shift += 7;
        }
        return val;
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, b.length);
        out.writeBytes(b);
    }

    private static String readString(byte[] buf, int[] pos) {
        int len = readVarInt(buf, pos);
        int end = Math.min(buf.length, pos[0] + len);
        String s = new String(buf, pos[0], end - pos[0], StandardCharsets.UTF_8);
        pos[0] = end;
        return s;
    }

    private static void writeUuid(ByteArrayOutputStream out, UUID u) {
        writeLong(out, u.getMostSignificantBits());
        writeLong(out, u.getLeastSignificantBits());
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        for (int i = 56; i >= 0; i -= 8) out.write((int) ((v >>> i) & 0xFF));
    }

    private static long readLong(byte[] buf, int[] pos) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (buf[pos[0]++] & 0xFFL);
        return v;
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        for (int i = 24; i >= 0; i -= 8) out.write((v >>> i) & 0xFF);
    }

    private static int readInt(byte[] buf, int[] pos) {
        int v = 0;
        for (int i = 0; i < 4; i++) v = (v << 8) | (buf[pos[0]++] & 0xFF);
        return v;
    }

    private static void writeFloat(ByteArrayOutputStream out, float f) {
        writeInt(out, Float.floatToRawIntBits(f));
    }

    private static float readFloat(byte[] buf, int[] pos) {
        return Float.intBitsToFloat(readInt(buf, pos));
    }

    private static void writeDouble(ByteArrayOutputStream out, double d) {
        writeLong(out, Double.doubleToRawLongBits(d));
    }

    private static double readDouble(byte[] buf, int[] pos) {
        return Double.longBitsToDouble(readLong(buf, pos));
    }
}
