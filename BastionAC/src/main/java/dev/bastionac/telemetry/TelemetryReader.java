package dev.bastionac.telemetry;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

import static dev.bastionac.telemetry.TelemetryFormat.*;

/**
 * Decodes a session file into {@link SessionData}. A file that is still being
 * written (or whose server died) simply ends early: the reader keeps what it
 * got and marks the data {@link SessionData#truncated}.
 *
 * <p>Records outside {@code [fromMs, toMs]} are decoded — the delta encodings
 * need every one of them — but not kept.
 */
public final class TelemetryReader {

    private final DataInputStream in;
    private final SessionData out = new SessionData();
    private final long fromMs, toMs;
    private long ts;
    private long qx, qy, qz;
    private boolean havePos;
    private boolean oldUnknownProtocol;
    private int input, env, ground = -1, tickIndex, serverTickIndex, world;
    private float speed = Float.NaN;
    private double lastX = Double.NaN, lastY = Double.NaN, lastZ = Double.NaN;

    private TelemetryReader(InputStream raw, long fromMs, long toMs) {
        this.in = new DataInputStream(raw);
        this.fromMs = fromMs;
        this.toMs = toMs;
    }

    public static SessionData read(Path file) throws IOException {
        return read(file, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    /** Bounded dossier lookup. Via may resolve the version after the header was written. */
    public static int readProtocol(Path file) throws IOException {
        try (InputStream raw = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            return new TelemetryReader(raw, Long.MAX_VALUE, Long.MIN_VALUE).run(true).protocol;
        }
    }

    public static SessionData read(Path file, long fromMs, long toMs) throws IOException {
        try (InputStream raw = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file), 64 * 1024), 64 * 1024)) {
            return new TelemetryReader(raw, fromMs, toMs).run();
        }
    }

    /** Raw (already un-gzipped) bytes — tests. */
    public static SessionData readRaw(byte[] bytes) throws IOException {
        return readRaw(bytes, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    /** Raw bytes with the same window semantics as file replay (also used by synthetic tests). */
    public static SessionData readRaw(byte[] bytes, long fromMs, long toMs) throws IOException {
        return new TelemetryReader(new ByteArrayInputStream(bytes), fromMs, toMs).run();
    }

    private SessionData run() throws IOException {
        return run(false);
    }

    private SessionData run(boolean protocolOnly) throws IOException {
        int magic = in.readInt();
        if (magic != MAGIC) throw new IOException("not a BastionAC session file");
        int version = in.readUnsignedByte();
        if (version < 1 || version > VERSION) throw new IOException("unsupported session format v" + version);
        out.formatVersion = version;
        out.headerJson = str();
        parseHeader(out.headerJson);
        ts = out.startMs;
        try {
            while (!protocolOnly || out.protocol < 0 && out.records < 1024) {
                int type;
                try {
                    type = in.readUnsignedByte();
                } catch (EOFException end) {
                    break;
                }
                ts += zigzag();
                // Decode the prefix for its clock context, but never let a
                // record after the requested window lend time or ticks to it.
                if (out.clockHistoryAvailable && ts >= out.startMs && ts <= toMs)
                    out.clockToMs = Math.max(out.clockToMs, ts);
                record(type, protocolOnly);
                out.records++;
            }
        } catch (EOFException | java.util.zip.ZipException cut) {
            // A live or crashed session: the gzip trailer is missing or a chunk is half-written.
            out.truncated = true;
        } catch (IOException cut) {
            if (String.valueOf(cut.getMessage()).contains("Unexpected end")) out.truncated = true;
            else throw cut;
        }
        out.lastWorld = world;
        return out;
    }

    private void parseHeader(String json) {
        try {
            com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
            out.uuid = o.has("uuid") ? o.get("uuid").getAsString() : "";
            out.name = o.has("name") ? o.get("name").getAsString() : "";
            out.recordsWaterSurface = o.has("waterSurface") && o.get("waterSurface").isJsonPrimitive()
                    && o.get("waterSurface").getAsBoolean();
            if (o.has("protocol") && o.get("protocol").isJsonPrimitive() && o.getAsJsonPrimitive("protocol").isNumber()) {
                out.protocol = o.get("protocol").getAsInt();
                // Old writers clamped unknown (-1) to zero in R_CLIENT only.
                oldUnknownProtocol = out.protocol < 0 && !o.has("signedProtocol");
            }
            out.startMs = o.has("start") ? o.get("start").getAsLong() : 0L;
            if (o.has("start") && o.get("start").isJsonPrimitive()
                    && o.getAsJsonPrimitive("start").isNumber()) {
                // A missing, fractional or malformed origin is not a known
                // pre-packet waiting period. Keep ordinary decoding tolerant.
                try {
                    Long.parseLong(o.get("start").getAsString());
                    out.clockHistoryAvailable = true;
                } catch (NumberFormatException ignored) { }
            }
        } catch (RuntimeException ignored) {
            // A damaged header still leaves the records readable.
        }
    }

    private boolean inWindow() {
        boolean in = ts >= fromMs && ts <= toMs;
        if (in) {
            if (ts < out.firstT) out.firstT = ts;
            if (ts > out.lastT) out.lastT = ts;
        }
        return in;
    }

    private void record(int type, boolean protocolOnly) throws IOException {
        if (out.formatVersion == 1 && type > R_FIREWORK) throw new IOException("invalid v1 record " + type);
        switch (type) {
            case R_INTERACT_CTX -> {
                int mask = in.readUnsignedByte();
                if (inWindow() && mask != 0) {
                    out.interactCtxT.add(ts);
                    out.interactCtxMask.add(mask);
                }
            }
            case R_TERRAIN_SNAP -> {
                long center = in.readLong();
                int[] cells = ts >= fromMs && ts <= toMs ? new int[TERRAIN_CELLS] : null;
                for (int i = 0; i < TERRAIN_CELLS;) {
                    int run = varint(), state = varint();
                    if (run <= 0 || run > TERRAIN_CELLS - i || state < 0) throw new IOException("invalid terrain run");
                    if (cells != null) java.util.Arrays.fill(cells, i, i + run, state - 1);
                    i += run;
                }
                if (inWindow()) {
                    out.terrainOrder.add(out.records);
                    out.terrainSnaps.add(new SessionData.TerrainSnap(ts, center, world, cells));
                }
            }
            case R_MOVE -> {
                int flags = in.readUnsignedByte();
                if ((flags & MV_POS) != 0) {
                    long dx = zigzag(), dy = zigzag(), dz = zigzag();
                    if (!havePos) {
                        qx = 0;
                        qy = 0;
                        qz = 0;
                        havePos = true;
                    }
                    qx += dx;
                    qy += dy;
                    qz += dz;
                    lastX = qx / Q;
                    lastY = qy / Q;
                    lastZ = qz / Q;
                }
                float yaw = Float.NaN, pitch = Float.NaN;
                if ((flags & MV_LOOK) != 0) {
                    yaw = in.readFloat();
                    pitch = in.readFloat();
                }
                if (inWindow()) {
                    out.moveT.add(ts);
                    out.moveFlags.add(flags);
                    out.moveX.add(lastX);
                    out.moveY.add(lastY);
                    out.moveZ.add(lastZ);
                    out.moveYaw.add(yaw);
                    out.movePitch.add(pitch);
                    out.moveInput.add(input);
                    out.moveEnv.add(env);
                    out.moveGround.add(ground);
                    out.moveSpeed.add(speed);
                    out.moveTick.add(tickIndex);
                    out.moveServerTick.add(serverTickIndex);
                }
            }
            case R_TICK_END -> {
                tickIndex++;
                if (out.clockHistoryAvailable && ts >= out.startMs && ts <= toMs) out.clockTicks++;
                if (inWindow()) out.tickEndT.add(ts);
            }
            case R_SERVER_TICK -> {
                serverTickIndex++;
                if (inWindow()) out.serverTickT.add(ts);
            }
            case R_INPUT -> {
                input = in.readUnsignedByte();
                out.hasInput = true;
                if (inWindow()) {
                    out.inputT.add(ts);
                    out.inputBits.add(input);
                }
            }
            case R_ENV -> {
                env = varint();
                if (inWindow()) {
                    out.envT.add(ts);
                    out.envBits.add(env);
                }
            }
            case R_GROUND -> ground = varint();
            case R_SPEED -> speed = in.readFloat();
            case R_TP_SENT -> {
                int id = varint();
                double x = in.readDouble(), y = in.readDouble(), z = in.readDouble();
                in.readUnsignedByte();
                if (inWindow()) {
                    out.tpSentT.add(ts);
                    out.tpSentId.add(id);
                    out.tpX.add(x);
                    out.tpY.add(y);
                    out.tpZ.add(z);
                }
            }
            case R_TP_CONFIRM -> {
                int id = varint();
                int valid = in.readUnsignedByte();
                if (inWindow()) {
                    out.tpConfT.add(ts);
                    out.tpConfId.add(id);
                    out.tpConfValid.add(valid);
                    out.tpConfMoves.add(out.moveT.n);
                }
            }
            case R_CORRECTION -> {
                int reason = in.readUnsignedByte();
                double cx = in.readDouble(), cy = in.readDouble(), cz = in.readDouble();
                double sx = in.readDouble(), sy = in.readDouble(), sz = in.readDouble();
                int block = varint();
                if (inWindow()) {
                    out.corrT.add(ts);
                    out.corrReason.add(reason);
                    out.corrCX.add(cx);
                    out.corrCY.add(cy);
                    out.corrCZ.add(cz);
                    out.corrSX.add(sx);
                    out.corrSY.add(sy);
                    out.corrSZ.add(sz);
                    out.corrBlock.add(block);
                }
            }
            case R_VELOCITY -> {
                float x = in.readFloat(), y = in.readFloat(), z = in.readFloat();
                int ex = in.readUnsignedByte();
                if (inWindow()) {
                    out.velT.add(ts);
                    out.velX.add(x);
                    out.velY.add(y);
                    out.velZ.add(z);
                    out.velExplosion.add(ex);
                }
            }
            case R_STATE -> {
                SessionData.State s = new SessionData.State();
                s.t = ts;
                s.serverTick = varlong();
                s.mspt = in.readFloat();
                s.lastTickMs = in.readFloat();
                s.ping = varint();
                s.timerBalance = in.readFloat();
                s.timerWorst = in.readFloat();
                s.x = in.readDouble();
                s.y = in.readDouble();
                s.z = in.readDouble();
                s.yaw = in.readFloat();
                s.pitch = in.readFloat();
                s.health = in.readFloat();
                s.food = in.readUnsignedByte();
                s.gameMode = in.readUnsignedByte();
                s.flags = varint();
                s.speedAttr = in.readFloat();
                s.gravity = in.readFloat();
                s.jumpStrength = in.readFloat();
                s.stepHeight = in.readFloat();
                s.world = in.readUnsignedByte();
                world = s.world;
                s.blockAtFeet = varint();
                s.vehicleType = varint();
                int n = in.readUnsignedByte();
                s.effects = new int[n * 3];
                for (int i = 0; i < n; i++) {
                    s.effects[i * 3] = varint();
                    s.effects[i * 3 + 1] = in.readUnsignedByte();
                    s.effects[i * 3 + 2] = varint();
                }
                if (inWindow()) out.states.add(s);
                else if (ts < fromMs && (out.priorState == null || ts >= out.priorState.t)) out.priorState = s;
            }
            case R_ACTION -> {
                int action = in.readUnsignedByte();
                long pos = in.readLong();
                int face = in.readUnsignedByte();
                varint();   // sequence
                int state = varint();
                float breakTicks = in.readFloat();
                int tool = varint();
                int exposed = in.readUnsignedByte();
                if (inWindow()) {
                    out.actionT.add(ts);
                    out.actionTick.add(tickIndex);
                    out.actionServerTick.add(serverTickIndex);
                    out.actionMoves.add(out.moveT.n);
                    out.actionSlots.add(out.slotT.n);
                    out.actionKind.add(action);
                    out.actionPos.add(pos);
                    out.actionFace.add(face);
                    out.actionState.add(state);
                    out.actionBreakTicks.add(breakTicks);
                    out.actionTool.add(tool);
                    out.actionExposed.add(exposed);
                }
            }
            case R_BROKEN -> {
                long pos = in.readLong();
                int state = varint();
                int exposed = in.readUnsignedByte();
                if (inWindow()) {
                    out.brokenT.add(ts);
                    out.brokenPos.add(pos);
                    out.brokenState.add(state);
                    out.brokenExposed.add(exposed);
                    out.brokenWorld.add(world);
                    out.brokenOrder.add(out.records);
                }
            }
            case R_ORE_CONTEXT -> {
                long pos = in.readLong();
                byte[] cells = new byte[126];
                for (int i = 0; i < 126; i += 2) {
                    int b = in.readUnsignedByte();
                    cells[i] = (byte) (b >>> 4);
                    cells[i + 1] = (byte) (b & 0xF);
                }
                if (inWindow()) out.oreContexts.add(new SessionData.OreContext(ts, pos, java.util.Arrays.copyOf(cells, 125)));
            }
            case R_PLACE -> {
                int hand = in.readUnsignedByte();
                long pos = in.readLong();
                int face = in.readUnsignedByte();
                float hx = in.readFloat(), hy = in.readFloat(), hz = in.readFloat();
                int inside = in.readUnsignedByte();
                int item = varint();
                varint();
                if (inWindow()) {
                    out.placeT.add(ts);
                    out.placeMoves.add(out.moveT.n);
                    out.placeTick.add(tickIndex);
                    out.placeInside.add(inside);
                    out.placeHand.add(hand);
                    out.placePos.add(pos);
                    out.placeFace.add(face);
                    out.placeHX.add(hx);
                    out.placeHY.add(hy);
                    out.placeHZ.add(hz);
                    out.placeItem.add(item);
                    out.placeWorld.add(world);
                    out.placeOrder.add(out.records);
                }
            }
            case R_USE_ITEM -> {
                int hand = in.readUnsignedByte(), item = varint();
                float yaw = in.readFloat(), pitch = in.readFloat();
                if (ts < fromMs) { out.priorUseItem = item; out.priorUseT = ts; }
                if (inWindow()) {
                    out.useT.add(ts); out.useHand.add(hand); out.useItem.add(item);
                    out.useYaw.add(yaw); out.usePitch.add(pitch);
                }
            }
            case R_ATTACK -> {
                SessionData.Attack a = new SessionData.Attack();
                a.t = ts;
                a.tick = tickIndex;
                a.world = world;
                a.moves = out.moveT.n;
                a.states = out.states.size();
                a.actions = out.actionT.n;
                a.slots = out.slotT.n;
                a.uses = out.useT.n;
                a.targetId = varint();
                a.targetType = varint();
                a.flags = in.readUnsignedByte();
                a.eyeX = in.readDouble();
                a.eyeY = in.readDouble();
                a.eyeZ = in.readDouble();
                a.cx = in.readDouble();
                a.cy = in.readDouble();
                a.cz = in.readDouble();
                a.halfWidth = in.readFloat();
                a.height = in.readFloat();
                a.yaw = in.readFloat();
                a.pitch = in.readFloat();
                a.distance = in.readFloat();
                a.aimError = in.readFloat();
                a.cooldown = in.readFloat();
                a.tvx = in.readFloat();
                a.tvy = in.readFloat();
                a.tvz = in.readFloat();
                a.ping = varint();
                if (inWindow()) out.attacks.add(a);
            }
            case R_SWING -> {
                int hand = in.readUnsignedByte();
                if (inWindow()) {
                    out.swingT.add(ts);
                    out.swingTick.add(tickIndex);
                    out.swingHand.add(hand);
                }
            }
            case R_SLOT -> {
                int slot = in.readUnsignedByte();
                if (inWindow()) {
                    out.slotT.add(ts);
                    out.slotValue.add(slot);
                    out.slotServerTick.add(serverTickIndex);
                }
            }
            case R_CLICK -> {
                int sync = varint(), slot = (int) zigzag();
                int button = in.readUnsignedByte(), action = in.readUnsignedByte();
                int open = in.readUnsignedByte();
                if (inWindow()) {
                    out.clickT.add(ts);
                    out.clickSync.add(sync);
                    out.clickSlot.add(slot);
                    out.clickButton.add(button);
                    out.clickAction.add(action);
                    out.clickScreenOpen.add(open);
                }
            }
            case R_CLOSE -> {
                varint();
                if (inWindow()) out.closeT.add(ts);
            }
            case R_TARGET -> {
                int id = varint();
                float dx = in.readFloat(), dy = in.readFloat(), dz = in.readFloat();
                float hw = in.readFloat(), h = in.readFloat();
                if (inWindow()) {
                    out.targetT.add(ts);
                    out.targetId.add(id);
                    out.targetDX.add(dx);
                    out.targetDY.add(dy);
                    out.targetDZ.add(dz);
                    out.targetHW.add(hw);
                    out.targetH.add(h);
                }
            }
            case R_DAMAGE -> {
                float amount = in.readFloat();
                String dt = str();
                varint();
                if (inWindow()) {
                    out.damageT.add(ts);
                    out.damageAmount.add(amount);
                    out.damageType.add(dt);
                }
            }
            case R_PONG -> {
                int rtt = varint();
                if (inWindow()) {
                    out.pongT.add(ts);
                    out.pongRtt.add(rtt);
                }
            }
            case R_KEEPALIVE -> {
                int rtt = varint();
                if (inWindow()) {
                    out.keepAliveT.add(ts);
                    out.keepAliveRtt.add(rtt);
                }
            }
            case R_CLIENT -> {
                String brand = str();
                int protocol = varint();
                String locale = str();
                int distance = in.readUnsignedByte();
                in.readUnsignedByte();
                in.readUnsignedByte();
                in.readUnsignedByte();
                int n = varint();
                var channels = new java.util.ArrayList<String>();
                for (int i = 0; i < n; i++) channels.add(str());
                // Protocol is connection context, including a Via correction in the prefix.
                if ((protocolOnly || ts <= toMs) && (protocol > 0 || protocol == 0 && !oldUnknownProtocol))
                    out.protocol = protocol;
                if (inWindow()) {
                    out.clients.add(new SessionData.ClientSnapshot(ts, brand, java.util.List.copyOf(channels)));
                    out.brand = brand;
                    out.locale = locale;
                    out.viewDistance = distance;
                    out.channels.clear();
                    out.channels.addAll(channels);
                }
            }
            case R_FLAG -> {
                String check = str();
                float vl = in.readFloat();
                String details = str();
                if (inWindow()) {
                    out.flagT.add(ts);
                    out.flagCheck.add(check);
                    out.flagVl.add(vl);
                    out.flagDetails.add(details);
                }
            }
            case R_AC_ACTION -> {
                int kind = in.readUnsignedByte();
                String text = str();
                if (inWindow()) {
                    out.actT.add(ts);
                    out.actKind.add(kind);
                    out.actText.add(text);
                }
            }
            case R_LIFE -> {
                int kind = in.readUnsignedByte();
                int w = in.readUnsignedByte();
                if (kind == LIFE_WORLD || kind == LIFE_RESPAWN) world = w;
                double x = in.readDouble(), y = in.readDouble(), z = in.readDouble();
                if (kind == LIFE_RESPAWN || kind == LIFE_WORLD) havePos = false;
                if (inWindow()) {
                    out.lifeT.add(ts);
                    out.lifeKind.add(kind);
                    out.lifeWorld.add(w);
                    out.lifeX.add(x);
                    out.lifeY.add(y);
                    out.lifeZ.add(z);
                }
            }
            case R_NOTE -> {
                String text = str();
                if (inWindow()) {
                    if (text.startsWith("kb1:") && readImpulse(text)) break;
                    out.noteT.add(ts);
                    out.notes.add(text);
                }
            }
            case R_VEHICLE -> {
                int mounted = in.readUnsignedByte();
                varint();
                varint();
                if (inWindow()) {
                    out.vehicleT.add(ts);
                    out.vehicleMounted.add(mounted);
                }
            }
            case R_FIREWORK -> {
                int life = varint();
                if (inWindow()) {
                    out.fireworkT.add(ts);
                    out.fireworkLife.add(life);
                } else if (ts < fromMs) out.priorFireworkT = Math.max(out.priorFireworkT, ts);
            }
            default -> throw new IOException("unknown record type " + type + " at record " + out.records);
        }
    }

    private boolean readImpulse(String text) {
        int end = out.moveT.n - 1;
        if (end < 0 || out.velT.n == 0 || out.moveT.a[end] != ts) return false;
        String[] fields = text.split(":", 8);
        if (fields.length != 7) return false;
        try {
            // The live verifier writes the note after the last move's environment scan.
            out.impulseWindows.add(new SessionData.ImpulseWindow(out.velT.n - 1, end, env,
                    Long.parseLong(fields[1]), Long.parseLong(fields[2]), Integer.parseInt(fields[3]),
                    Double.parseDouble(fields[4]), Double.parseDouble(fields[5]), Double.parseDouble(fields[6])));
            return true;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    // ---------------------------------------------------------------- primitives

    private int varint() throws IOException {
        int v = 0, shift = 0;
        while (true) {
            int b = in.readUnsignedByte();
            v |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return v;
            shift += 7;
            if (shift > 35) throw new IOException("varint too long");
        }
    }

    private long varlong() throws IOException {
        long v = 0;
        int shift = 0;
        while (true) {
            int b = in.readUnsignedByte();
            v |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return v;
            shift += 7;
            if (shift > 70) throw new IOException("varlong too long");
        }
    }

    private long zigzag() throws IOException {
        long v = varlong();
        return (v >>> 1) ^ -(v & 1);
    }

    private String str() throws IOException {
        int n = varint();
        if (n < 0 || n > 4 * (1 << 16)) throw new IOException("invalid BTL string length");
        byte[] b = new byte[n];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }
}
