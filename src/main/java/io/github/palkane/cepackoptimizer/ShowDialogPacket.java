package io.github.palkane.cepackoptimizer;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.nbt.NBT;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;

/** Matches vanilla Dialog.STREAM_CODEC's trusted, server-originated NBT reader. */
class ShowDialogPacket extends PacketWrapper<ShowDialogPacket> {
    private int holder;
    private NBT dialog;

    public ShowDialogPacket(PacketSendEvent event) { super(event); }

    /** Play encodes a registry holder; configuration uses CONTEXT_FREE_STREAM_CODEC (inline dialog only). */
    boolean holderPrefix() { return true; }

    @Override public void read() {
        holder = holderPrefix() ? readVarInt() : 0;
        dialog = holder == 0 ? readUnlimitedNBTRaw() : null;
    }

    @Override public void write() {
        if (holderPrefix()) writeVarInt(holder);
        if (holder == 0) writeNBTRaw(dialog);
    }

    @Override public void copy(ShowDialogPacket other) {
        holder = other.holder;
        dialog = other.dialog;
    }

    boolean translate(ClientResourceMappings mappings) {
        if (dialog == null) return false;
        NBT after = mappings.rewrite(dialog);
        if (dialog == after) return false;
        dialog = after;
        return true;
    }

    static final class Configuration extends ShowDialogPacket {
        public Configuration(PacketSendEvent event) { super(event); }
        @Override boolean holderPrefix() { return false; }
    }
}
