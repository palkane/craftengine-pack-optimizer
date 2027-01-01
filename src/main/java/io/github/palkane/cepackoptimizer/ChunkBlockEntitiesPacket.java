package io.github.palkane.cepackoptimizer;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Level chunk packet (1.18+) reduced to its block entities. Heightmaps, section palettes and light data
 * are copied byte for byte, so world blocks are never decoded or re-encoded.
 */
final class ChunkBlockEntitiesPacket extends PacketWrapper<ChunkBlockEntitiesPacket> {
    private static final byte[][] MARKERS = markers("font", "sprite", "item_model", "asset_id", "tooltip_style");
    record Entry(byte packedXZ, short y, int type, NBTCompound nbt) {}
    private byte[] head;
    private List<Entry> entities;
    private byte[] tail;

    public ChunkBlockEntitiesPacket(PacketSendEvent event) { super(event); }

    private static byte[][] markers(String... values) {
        byte[][] result = new byte[values.length][];
        for (int i = 0; i < values.length; i++) result[i] = values[i].getBytes(StandardCharsets.US_ASCII);
        return result;
    }

    /** Cheap byte scan: only chunks whose block entities can carry mapped presentation IDs are decoded. */
    static boolean mayContainResources(Object buffer) {
        int length = ByteBufHelper.readableBytes(buffer);
        byte[] bytes = new byte[length];
        ByteBufHelper.getBytes(buffer, ByteBufHelper.readerIndex(buffer), bytes);
        return mayContainResources(bytes);
    }

    static boolean mayContainResources(byte[] bytes) {
        for (int index = 0; index < bytes.length; index++) {
            byte first = bytes[index];
            if (first != 'f' && first != 's' && first != 'i' && first != 'a' && first != 't') continue;
            outer:
            for (byte[] marker : MARKERS) {
                if (marker[0] != first || index + marker.length > bytes.length) continue;
                for (int offset = 1; offset < marker.length; offset++)
                    if (bytes[index + offset] != marker[offset]) continue outer;
                return true;
            }
        }
        return false;
    }

    @Override public void read() {
        Object buffer = getBuffer();
        int start = ByteBufHelper.readerIndex(buffer);
        readInt();
        readInt();
        if (serverVersion.isNewerThanOrEquals(ServerVersion.V_1_21_5)) {
            int heightmaps = readVarInt();
            for (int i = 0; i < heightmaps; i++) {
                readVarInt();
                int longs = readVarInt();
                ByteBufHelper.skipBytes(buffer, Math.multiplyExact(longs, Long.BYTES));
            }
        } else {
            readNBT();
        }
        ByteBufHelper.skipBytes(buffer, readVarInt());
        int end = ByteBufHelper.readerIndex(buffer);
        head = new byte[end - start];
        ByteBufHelper.getBytes(buffer, start, head);
        int count = readVarInt();
        if (count < 0) throw new IllegalStateException("Negative block entity count");
        entities = new ArrayList<>(Math.min(count, 1024));
        for (int i = 0; i < count; i++)
            entities.add(new Entry(readByte(), readShort(), readVarInt(), readNBT()));
        tail = readBytes(ByteBufHelper.readableBytes(buffer));
    }

    @Override public void write() {
        writeBytes(head);
        writeVarInt(entities.size());
        for (Entry entry : entities) {
            writeByte(entry.packedXZ());
            writeShort(entry.y());
            writeVarInt(entry.type());
            writeNBT(entry.nbt());
        }
        writeBytes(tail);
    }

    @Override public void copy(ChunkBlockEntitiesPacket other) {
        head = other.head;
        entities = other.entities;
        tail = other.tail;
    }

    List<Entry> entities() { return entities; }

    boolean translate(ClientResourceMappings mappings) {
        List<Entry> updated = null;
        for (int index = 0; index < entities.size(); index++) {
            Entry entry = entities.get(index);
            NBTCompound after = entry.nbt() == null ? null : mappings.rewriteBlockEntity(entry.nbt());
            if (after != entry.nbt() && updated == null) updated = new ArrayList<>(entities.subList(0, index));
            if (updated != null)
                updated.add(after == entry.nbt() ? entry : new Entry(entry.packedXZ(), entry.y(), entry.type(), after));
        }
        if (updated == null) return false;
        entities = updated;
        return true;
    }
}
