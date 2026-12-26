const std = @import("std");
const terminal = @import("terminal.zig");
const Terminal = @import("../Terminal.zig");
const modes = @import("../modes.zig");
const Screen = @import("../Screen.zig");
const Style = @import("../style.zig").Style;
const Page = @import("../page.zig").Page;
const ImageStorage = @import("../kitty/graphics_storage.zig").ImageStorage;
const GraphicsImage = @import("../kitty/graphics_image.zig").Image;
const lib = @import("../lib.zig");
const wuffs = @import("wuffs");
const simd_base64 = @import("../../simd/base64.zig");

pub const LumaLayout = enum(u2) {
    bitmap = 0,
    dots_2x4 = 1,
    symbols_1x2 = 2,
};

pub const luma_max_dim: u32 = 4096;
pub const luma_max_block_bytes: usize = 4 * 1024 * 1024;
pub const luma_default_apc_max_bytes: usize = 6 * 1024 * 1024;
pub const luma_max_chunks: u32 = 65536;
pub const luma_query_reply = "\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1,h=1,e=1,r=1,y=1,p=1,T=1,H=1,A=1,S=1\x1b\\";

const dot_reg_cap: usize = 1024;
const dot_reg_mask: usize = dot_reg_cap - 1;
const dot_reg_max_load: usize = 768;
const luma_apc_cache_limit: usize = 64 * 1024;
const luma_held_max: usize = 4;
const ink_codepoint_base: u21 = 0xf0000;
const ink_codepoints: usize = 12;

const FutexMutex = struct {
    state: std.atomic.Value(u32) = .init(0),

    fn lock(self: *FutexMutex) void {
        if (self.state.cmpxchgWeak(0, 1, .acquire, .monotonic) == null) return;
        self.lockSlow();
    }

    fn lockSlow(self: *FutexMutex) void {
        while (self.state.swap(2, .acquire) != 0) {
            _ = std.os.linux.futex_4arg(&self.state.raw, .{ .cmd = .WAIT, .private = true }, 2, null);
        }
    }

    fn unlock(self: *FutexMutex) void {
        if (self.state.swap(0, .release) == 2) {
            _ = std.os.linux.futex_3arg(&self.state.raw, .{ .cmd = .WAKE, .private = true }, 1);
        }
    }
};

const DotRegEntry = struct {
    gen: u64 = 0,
    ptr: ?[*]const u8 = null,
    len: usize = 0,
    width: u32 = 0,
    height: u32 = 0,
};

var dot_reg_mutex: FutexMutex = .{};
var dot_reg_slots: [dot_reg_cap]DotRegEntry = @splat(.{});
var dot_reg_count: usize = 0;

fn dotRegHash(gen: u64) usize {
    return @intCast((gen *% 0x9E3779B97F4A7C15) >> 54);
}

fn dotRegFindLocked(gen: u64) ?usize {
    if (gen == 0 or dot_reg_count == 0) return null;
    var idx = dotRegHash(gen);
    for (0..dot_reg_cap) |_| {
        const slot = dot_reg_slots[idx];
        if (slot.gen == 0) return null;
        if (slot.gen == gen) return idx;
        idx = (idx + 1) & dot_reg_mask;
    }
    return null;
}

fn dotRegRemoveAtLocked(remove_idx: usize) void {
    var hole = remove_idx;
    var cur = (hole + 1) & dot_reg_mask;
    while (dot_reg_slots[cur].gen != 0) {
        const home = dotRegHash(dot_reg_slots[cur].gen);
        const dist_cur = (cur -% home) & dot_reg_mask;
        const dist_hole = (hole -% home) & dot_reg_mask;
        if (dist_hole < dist_cur) {
            dot_reg_slots[hole] = dot_reg_slots[cur];
            hole = cur;
        }
        cur = (cur + 1) & dot_reg_mask;
    }
    dot_reg_slots[hole] = .{};
    dot_reg_count -= 1;
}

fn dotRegEvictOldestLocked() void {
    var oldest_idx: ?usize = null;
    var oldest_gen: u64 = std.math.maxInt(u64);
    for (dot_reg_slots, 0..) |slot, idx| {
        if (slot.gen != 0 and slot.gen < oldest_gen) {
            oldest_gen = slot.gen;
            oldest_idx = idx;
        }
    }
    if (oldest_idx) |idx| dotRegRemoveAtLocked(idx);
}

fn dotRegUpsert(gen: u64, ptr: [*]const u8, len: usize, width: u32, height: u32) void {
    if (gen == 0) return;
    dot_reg_mutex.lock();
    defer dot_reg_mutex.unlock();
    if (dotRegFindLocked(gen)) |idx| {
        dot_reg_slots[idx] = .{ .gen = gen, .ptr = ptr, .len = len, .width = width, .height = height };
        return;
    }
    if (dot_reg_count >= dot_reg_max_load) dotRegEvictOldestLocked();
    var idx = dotRegHash(gen);
    while (dot_reg_slots[idx].gen != 0) {
        idx = (idx + 1) & dot_reg_mask;
    }
    dot_reg_slots[idx] = .{ .gen = gen, .ptr = ptr, .len = len, .width = width, .height = height };
    dot_reg_count += 1;
}

fn dotRegUnregister(gen: u64) void {
    if (gen == 0) return;
    dot_reg_mutex.lock();
    defer dot_reg_mutex.unlock();
    if (dotRegFindLocked(gen)) |idx| {
        dotRegRemoveAtLocked(idx);
    }
}

pub fn dotLock(
    generation: u64,
    out_ptr: *?[*]const u8,
    out_len: *usize,
    out_w: *u32,
    out_h: *u32,
) callconv(lib.calling_conv) c_int {
    if (generation == 0) return 0;
    dot_reg_mutex.lock();
    if (dotRegFindLocked(generation)) |idx| {
        const slot = dot_reg_slots[idx];
        out_ptr.* = slot.ptr;
        out_len.* = slot.len;
        out_w.* = slot.width;
        out_h.* = slot.height;
        return 1;
    }
    dot_reg_mutex.unlock();
    return 0;
}

pub fn dotUnlock() callconv(lib.calling_conv) void {
    dot_reg_mutex.unlock();
}

pub fn unregisterCurrentLumaImage(img: *GraphicsImage) void {
    if (img.luma_registered) {
        dotRegUnregister(img.generation);
        img.luma_registered = false;
    }
}

pub fn deinitLumaImage(img: *GraphicsImage, alloc: std.mem.Allocator) void {
    if (img.luma_registered) {
        dotRegUnregister(img.generation);
        img.luma_registered = false;
    }
    if (img.luma_prev_registered) {
        dotRegUnregister(img.luma_prev_gen);
        img.luma_prev_registered = false;
    }
    if (img.luma_prev_data.len > 0) {
        alloc.free(img.luma_prev_data);
        img.luma_prev_data = &.{};
    }
    img.luma_prev_gen = 0;
}

pub const LumaHeldBuf = struct {
    gen: u64 = 0,
    data: []u8 = &.{},
    registered: bool = false,
};

fn drainHeldBuffers(storage: *ImageStorage, alloc: std.mem.Allocator) void {
    if (storage.luma_held.items.len == 0) return;
    for (storage.luma_held.items) |entry| {
        if (entry.registered) dotRegUnregister(entry.gen);
        if (entry.data.len > 0) alloc.free(entry.data);
    }
    storage.luma_held.clearRetainingCapacity();
}

fn decodeBase64Strict(dest: []u8, src: []const u8) bool {
    const decoder = std.base64.standard.Decoder;
    if (src.len == 0) return dest.len == 0;
    if ((src.len & 3) != 0) return false;
    if (src.len < 64) {
        decoder.decode(dest, src) catch return false;
        return true;
    }
    if (src[src.len - 1] == '=') {
        const bulk_src = src[0 .. src.len - 4];
        const bulk_len = (bulk_src.len >> 2) * 3;
        if (bulk_len > dest.len) return false;
        const decoded = simd_base64.decodeStrict(bulk_src, dest[0..bulk_len], .required) catch return false;
        if (decoded.len != bulk_len) return false;
        decoder.decode(dest[bulk_len..], src[src.len - 4 ..]) catch return false;
        return true;
    }
    const decoded = simd_base64.decodeStrict(src, dest, .required) catch return false;
    return decoded.len == dest.len;
}

pub fn deinitLumaStorage(storage: *ImageStorage, alloc: std.mem.Allocator) void {
    storage.luma_loading = null;
    storage.luma_load_buf.deinit(alloc);
    storage.luma_load_buf = .empty;
    storage.luma_ink_buf.deinit(alloc);
    storage.luma_ink_buf = .empty;
    if (storage.luma_direct_buf.len > 0) {
        alloc.free(storage.luma_direct_buf);
        storage.luma_direct_buf = &.{};
    }
    if (storage.luma_zlib_buf.len > 0) {
        alloc.free(storage.luma_zlib_buf);
        storage.luma_zlib_buf = &.{};
    }
    drainHeldBuffers(storage, alloc);
    storage.luma_held.deinit(alloc);
    storage.luma_held = .empty;
}

pub const LumaApcPayload = struct {
    raw: []u8,
    owned: std.ArrayList(u8) = .empty,
    borrowed: bool = true,
    invalid: bool = false,

    pub fn deinit(self: *LumaApcPayload, alloc: std.mem.Allocator) void {
        if (!self.borrowed) {
            self.owned.deinit(alloc);
        }
        self.* = undefined;
    }
};

pub const LumaApcParser = struct {
    alloc: std.mem.Allocator,
    data: std.ArrayList(u8) = .empty,
    max_bytes: usize,
    invalid: bool = false,

    pub fn init(alloc: std.mem.Allocator, max_bytes: usize) LumaApcParser {
        return .{ .alloc = alloc, .max_bytes = max_bytes };
    }

    pub fn initWithBuf(alloc: std.mem.Allocator, buf: std.ArrayList(u8), max_bytes: usize) LumaApcParser {
        return .{ .alloc = alloc, .data = buf, .max_bytes = max_bytes };
    }

    pub fn deinit(self: *LumaApcParser) void {
        self.data.deinit(self.alloc);
        self.data = .empty;
    }

    pub fn feed(self: *LumaApcParser, byte: u8) void {
        if (self.invalid) return;
        if (self.data.items.len >= self.max_bytes) {
            self.invalidate();
            return;
        }
        self.data.append(self.alloc, byte) catch {
            self.invalidate();
        };
    }

    pub fn feedSlice(self: *LumaApcParser, bytes: []const u8) void {
        if (self.invalid or bytes.len == 0) return;
        if (bytes.len > self.max_bytes - self.data.items.len) {
            self.invalidate();
            return;
        }
        if (self.data.capacity == 0 and bytes.len > 64) {
            const init_cap = @min(self.max_bytes, @max(bytes.len, @as(usize, 4352)));
            self.data.ensureTotalCapacity(self.alloc, init_cap) catch {
                self.invalidate();
                return;
            };
        }
        self.data.appendSlice(self.alloc, bytes) catch {
            self.invalidate();
        };
    }

    fn invalidate(self: *LumaApcParser) void {
        if (self.data.capacity > luma_apc_cache_limit) {
            self.data.deinit(self.alloc);
            self.data = .empty;
        } else {
            self.data.items.len = 0;
        }
        self.invalid = true;
    }

    pub fn complete(
        self: *LumaApcParser,
        cache_out: *std.ArrayList(u8),
        alloc_out: *?std.mem.Allocator,
    ) LumaApcPayload {
        if (self.invalid) {
            if (self.data.capacity > 0 and self.data.capacity <= luma_apc_cache_limit) {
                self.data.items.len = 0;
                cache_out.* = self.data;
                alloc_out.* = self.alloc;
                self.data = .empty;
            } else {
                self.deinit();
            }
            return .{ .raw = &.{}, .borrowed = true, .invalid = true };
        }
        if (self.data.capacity <= luma_apc_cache_limit) {
            cache_out.* = self.data;
            alloc_out.* = self.alloc;
            self.data = .empty;
            return .{ .raw = cache_out.items, .borrowed = true, .invalid = false };
        }
        const owned_list = self.data;
        self.data = .empty;
        return .{ .raw = owned_list.items, .owned = owned_list, .borrowed = false, .invalid = false };
    }
};

pub const LumaLoading = struct {
    block_id: u32,
    cols: u32,
    rows: u32,
    layout: LumaLayout,
    expected_total: usize,
    next_seq: u32,
    frame_update: bool,
    ink_update: bool = false,
    compressed: bool,
    no_cursor_move: bool = false,
    direct_mode: bool = false,
    direct_len: usize = 0,
    bg_scale: ?u8 = null,
    dot_radius: ?u8 = null,
    hdr_peak: ?u8 = null,
    effects: ?u8 = null,
};

const wire = @import("../snapshot/io.zig");

pub fn saveLoading(writer: *std.Io.Writer, storage: *const ImageStorage) !void {
    const l = storage.luma_loading orelse return;
    const bytes = if (l.direct_mode) storage.luma_direct_buf[0..l.direct_len] else storage.luma_load_buf.items;
    try wire.writeInt(writer, u32, l.block_id);
    try wire.writeInt(writer, u32, l.cols);
    try wire.writeInt(writer, u32, l.rows);
    try wire.writeInt(writer, u32, l.next_seq);
    try writer.writeByte(@backingInt(l.layout));
    try writer.writeByte(if (l.frame_update) 'f' else if (l.ink_update) 'p' else 't');
    try writer.writeByte(@intFromBool(l.compressed));
    try writer.writeByte(@intFromBool(l.no_cursor_move));
    try writer.writeByte(l.bg_scale orelse 255);
    try writer.writeByte(l.dot_radius orelse 255);
    try writer.writeByte(l.hdr_peak orelse 255);
    try writer.writeByte(l.effects orelse 255);
    try wire.writeInt(writer, u32, @intCast(bytes.len));
    try writer.writeAll(bytes);
}

fn readOpt(reader: *std.Io.Reader, min: u8, max: u8) !?u8 {
    const n = try reader.takeByte();
    if (n == 255) return null;
    if (n > max or (n != 0 and n < min)) return error.EndOfStream;
    return n;
}

pub fn loadLoading(reader: *std.Io.Reader, alloc: std.mem.Allocator, storage: *ImageStorage, limit: usize) !void {
    const id = try wire.readInt(reader, u32);
    const cols = try wire.readInt(reader, u32);
    const rows = try wire.readInt(reader, u32);
    const seq = try wire.readInt(reader, u32);
    const layout: LumaLayout = switch (try reader.takeByte()) {
        1 => .dots_2x4,
        2 => .symbols_1x2,
        else => return error.EndOfStream,
    };
    const action = try reader.takeByte();
    const z = try reader.takeByte();
    const fixed = try reader.takeByte();
    if (id == 0 or cols == 0 or cols > luma_max_dim or rows == 0 or rows > luma_max_dim or
        seq == 0 or seq > luma_max_chunks or z > 1 or fixed > 1 or (fixed == 1 and action != 't') or
        (action != 't' and action != 'f' and !(action == 'p' and layout == .dots_2x4))) return error.EndOfStream;
    const total = @as(usize, cols) * rows * @as(usize, if (layout == .dots_2x4) 24 else 8);
    if (total > luma_max_block_bytes or total > storage.total_limit) return error.EndOfStream;
    const state: LumaLoading = .{
        .block_id = id,
        .cols = cols,
        .rows = rows,
        .layout = layout,
        .expected_total = total,
        .next_seq = seq,
        .frame_update = action == 'f',
        .ink_update = action == 'p',
        .compressed = z == 1,
        .no_cursor_move = fixed == 1,
        .bg_scale = try readOpt(reader, 0, 64),
        .dot_radius = try readOpt(reader, 20, 50),
        .hdr_peak = try readOpt(reader, 12, 80),
        .effects = try readOpt(reader, 0, 15),
    };
    const count = try wire.readInt(reader, u32);
    if (count > limit or count > total + (if (z == 1) (total >> 3) + 4096 else 0)) return error.EndOfStream;
    try storage.luma_load_buf.resize(alloc, count);
    try reader.readSliceAll(storage.luma_load_buf.items);
    storage.luma_loading = state;
}

const StreamConfig = struct {
    id: u16 = 0,
    rate: u16 = 0,
    channels: u8 = 0,
    volume: u8 = 100,
    paused: bool = false,
};

pub const MediaState = struct {
    raw_touch: bool = false,
    scale_cols: u16 = 0,
    scale_delta: i16 = 0,
    streams: [8]StreamConfig = @splat(.{}),

    fn change(self: *MediaState, op: LumaAudioOp, id: u32, rate: ?u32, channels: ?u32, volume: ?u32) void {
        if (id == 0 and op == .close) {
            self.streams = @splat(.{});
            return;
        }
        var empty: ?*StreamConfig = null;
        for (&self.streams) |*s| {
            if (s.id == 0 and empty == null) empty = s;
            if (s.id != id) continue;
            switch (op) {
                .open => empty = s,
                .close => s.* = .{},
                .pause, .resume_ => s.paused = op == .pause,
                .vol => s.volume = @intCast(volume.?),
                else => {},
            }
            break;
        }
        if (op == .open) {
            const slot = empty orelse return;
            slot.* = .{ .id = @intCast(id), .rate = @intCast(rate.?), .channels = @intCast(channels.?), .volume = @intCast(volume orelse 100) };
        }
    }

    pub fn save(self: *const MediaState, w: *std.Io.Writer) !void {
        try w.writeByte(@intFromBool(self.raw_touch));
        try wire.writeInt(w, u16, self.scale_cols);
        try wire.writeInt(w, i16, self.scale_delta);
        for (self.streams) |s| {
            if (s.id == 0) continue;
            try wire.writeInt(w, u16, s.id);
            try wire.writeInt(w, u16, s.rate);
            try w.writeByte(s.channels);
            try w.writeByte(s.volume);
            try w.writeByte(@intFromBool(s.paused));
        }
        try wire.writeInt(w, u16, 0);
    }

    pub fn load(r: *std.Io.Reader) !MediaState {
        const raw_touch = (try r.takeByte()) == 1;
        const scale_cols = try wire.readInt(r, u16);
        const scale_delta = try wire.readInt(r, i16);
        const base_cols = scale_cols & 0x7fff;
        const valid_cols = scale_cols == 0 or scale_cols == 0xfffe or scale_cols == 0xffff or (base_cols >= 16 and base_cols <= 400);
        if (!valid_cols or scale_delta < -256 or scale_delta > 256) return error.EndOfStream;
        var state: MediaState = .{ .raw_touch = raw_touch, .scale_cols = scale_cols, .scale_delta = scale_delta };
        var index: usize = 0;
        while (true) : (index += 1) {
            const id = try wire.readInt(r, u16);
            if (id == 0) return state;
            if (index == state.streams.len) return error.EndOfStream;
            const rate = try wire.readInt(r, u16);
            const channels = try r.takeByte();
            const volume = try r.takeByte();
            const paused = try r.takeByte();
            if (rate < 8000 or rate > 48000 or channels < 1 or channels > 2 or volume > 100 or paused > 1) return error.EndOfStream;
            state.streams[index] = .{ .id = id, .rate = rate, .channels = channels, .volume = volume, .paused = paused == 1 };
        }
    }
};

pub fn restoreMedia(handle: terminal.Terminal) callconv(lib.calling_conv) void {
    const wrapper = handle orelse return;
    const handler = &wrapper.stream.handler;
    const send = handler.effects.write_pty orelse return;
    const state = &wrapper.terminal.luma_media;
    if (state.raw_touch) send(handler, "v=1,a=m,e=1");
    var buf: [96]u8 = undefined;
    if (state.scale_cols == 0xfffe) {
        send(handler, "v=1,a=s,c=max");
    } else if (state.scale_cols != 0 and state.scale_cols != 0xffff) {
        const base_cols = state.scale_cols & 0x7fff;
        if (base_cols >= 16 and base_cols <= 400) {
            if ((state.scale_cols & 0x8000) != 0) {
                send(handler, std.fmt.bufPrint(&buf, "v=1,a=s,c={d},p=1", .{base_cols}) catch unreachable);
            } else {
                send(handler, std.fmt.bufPrint(&buf, "v=1,a=s,c={d}", .{base_cols}) catch unreachable);
            }
        }
    }
    if (state.scale_delta != 0) {
        var rem: i32 = state.scale_delta;
        while (rem != 0) {
            const step: i32 = std.math.clamp(rem, -16, 16);
            send(handler, std.fmt.bufPrint(&buf, "v=1,a=s,d={d}", .{step}) catch unreachable);
            rem -= step;
        }
    }
    for (state.streams) |s| {
        if (s.id == 0) continue;
        send(handler, std.fmt.bufPrint(&buf, "v=1,a=a,o=open,i={d},r={d},c={d},f=s16le,v={d}", .{ s.id, s.rate, s.channels, s.volume }) catch unreachable);
        if (s.paused) send(handler, std.fmt.bufPrint(&buf, "v=1,a=a,o=pause,i={d}", .{s.id}) catch unreachable);
    }
}

pub const LumaSlot = struct {
    client_id: u32 = 0,
    internal_id: u32 = 0,
};

const LumaAction = enum {
    query,
    transmit,
    frame,
    ink,
    cancel,
};

fn parseStrictU32(s: []const u8) ?u32 {
    if (s.len == 0) return null;
    var value: u32 = 0;
    for (s) |ch| {
        if (ch < '0' or ch > '9') return null;
        value = std.math.mul(u32, value, 10) catch return null;
        value = std.math.add(u32, value, @as(u32, ch - '0')) catch return null;
    }
    return value;
}

fn restoreLumaSlots(storage: *ImageStorage) void {
    if (!storage.luma_slot_restore) return;
    storage.luma_slot_restore = false;
    var it = storage.images.iterator();
    while (it.next()) |entry| {
        const img = entry.value_ptr;
        if (img.luma_slot == 0 or img.luma_rank == 0 or img.luma_rank > storage.luma_slots.len) continue;
        storage.luma_slots[img.luma_rank - 1] = .{ .client_id = img.luma_slot, .internal_id = img.id };
    }
}

fn rememberLumaSlot(storage: *ImageStorage, client_id: u32, internal_id: u32) void {
    restoreLumaSlots(storage);
    if (storage.luma_slots[0].client_id == client_id and storage.luma_slots[0].internal_id == internal_id) {
        if (storage.images.getPtr(internal_id)) |img| {
            if (img.luma_slot == client_id and img.luma_rank == 1) return;
        }
    }
    var next: [8]LumaSlot = @splat(.{});
    next[0] = .{ .client_id = client_id, .internal_id = internal_id };
    var count: usize = 1;
    for (storage.luma_slots) |slot| {
        if (slot.client_id == 0) continue;
        const img = storage.images.getPtr(slot.internal_id) orelse continue;
        if (img.luma_slot != slot.client_id) continue;
        if (slot.client_id == client_id or count == next.len) {
            img.luma_slot = 0;
            img.luma_rank = 0;
            continue;
        }
        next[count] = slot;
        count += 1;
    }
    storage.luma_slots = next;
    for (next[0..count], 1..) |slot, rank| {
        const img = storage.images.getPtr(slot.internal_id) orelse continue;
        img.luma_slot = slot.client_id;
        img.luma_rank = @intCast(rank);
    }
}

fn resolveLumaSlot(storage: *ImageStorage, client_id: u32) ?u32 {
    restoreLumaSlots(storage);
    for (storage.luma_slots) |slot| {
        if (slot.client_id != client_id) continue;
        const img = storage.images.getPtr(slot.internal_id) orelse return null;
        if (img.luma_slot == client_id and img.metadata.placement_count > 0) return img.id;
    }
    return null;
}

fn validLumaBytes(layout: LumaLayout, bytes: []const u8) bool {
    if (layout != .symbols_1x2) return true;
    if ((bytes.len & 3) != 0) return false;
    var index: usize = 0;
    while (index < bytes.len) : (index += 4) {
        if (bytes[index] > 7) return false;
    }
    return true;
}

fn ensureZlibDecoderBuf(storage: *ImageStorage, alloc: std.mem.Allocator) ?[]align(16) u8 {
    const need = wuffs.zlib.decoderSize();
    if (storage.luma_zlib_buf.len == need) return storage.luma_zlib_buf;
    if (storage.luma_zlib_buf.len > 0) {
        alloc.free(storage.luma_zlib_buf);
        storage.luma_zlib_buf = &.{};
    }
    const buf = alloc.alignedAlloc(u8, .@"16", need) catch return null;
    storage.luma_zlib_buf = buf;
    return buf;
}

fn decodeLumaInto(
    storage: *ImageStorage,
    alloc: std.mem.Allocator,
    transmitted: []const u8,
    dest: []u8,
    compressed: bool,
) bool {
    if (!compressed) {
        if (transmitted.len != dest.len) return false;
        @memcpy(dest, transmitted);
        return true;
    }
    const decoder_buf = ensureZlibDecoderBuf(storage, alloc) orelse return false;
    wuffs.zlib.decodeExactInto(decoder_buf, transmitted, dest) catch return false;
    return true;
}

pub fn cancelActive(alloc: std.mem.Allocator, t: *Terminal) void {
    _ = alloc;
    const storage = &t.screens.active.kitty_images;
    storage.luma_loading = null;
    storage.luma_load_buf.clearRetainingCapacity();
}

fn commitLumaBlock(
    io: std.Io,
    alloc: std.mem.Allocator,
    t: *Terminal,
    client_id: u32,
    cols: u32,
    rows: u32,
    layout: LumaLayout,
    no_cursor_move: bool,
    bg_scale: u8,
    dot_radius: u8,
    hdr_peak: u8,
    effect_bits: u8,
    transmitted: []const u8,
    expected_total: usize,
    compressed: bool,
) void {
    const img_width: u32 = switch (layout) {
        .dots_2x4 => cols * 2,
        .symbols_1x2 => cols,
        .bitmap => return,
    };
    const img_height: u32 = switch (layout) {
        .dots_2x4 => rows * 4,
        .symbols_1x2 => rows * 2,
        .bitmap => return,
    };
    const img_format = switch (layout) {
        .dots_2x4 => @import("../kitty/graphics_command.zig").Transmission.Format.rgb,
        .symbols_1x2 => @import("../kitty/graphics_command.zig").Transmission.Format.rgba,
        .bitmap => return,
    };

    const screen = t.screens.active;
    const storage = &screen.kitty_images;
    const owned_bytes = alloc.alloc(u8, expected_total) catch return;
    if (!decodeLumaInto(storage, alloc, transmitted, owned_bytes, compressed) or
        !validLumaBytes(layout, owned_bytes))
    {
        alloc.free(owned_bytes);
        return;
    }

    const id = storage.nextImageId(.implicit);
    storage.addImage(io, alloc, screen, .{
        .id = id,
        .number = 0,
        .width = img_width,
        .height = img_height,
        .format = img_format,
        .compression = .none,
        .luma_bg_scale = bg_scale,
        .luma_dot_radius = dot_radius,
        .luma_hdr_peak = hdr_peak,
        .luma_effects = effect_bits,
        .data = .{ .complete = owned_bytes },
        .metadata = .{
            .implicit_id = true,
            .luma_layout = @backingInt(layout),
        },
    }) catch {
        alloc.free(owned_bytes);
        return;
    };

    if (screen.cursor.pending_wrap or
        (screen.cursor.x > 0 and (@as(usize, screen.cursor.x) + @as(usize, cols)) > @as(usize, t.cols)))
    {
        t.index() catch {};
        screen.cursor.pending_wrap = false;
        screen.cursorHorizontalAbsolute(0);
    }

    const pin = screen.pages.trackPin(screen.cursor.page_pin.*) catch return;
    const placement: ImageStorage.Placement = .{
        .location = .{ .pin = pin },
        .x_offset = 0,
        .y_offset = 0,
        .source_x = 0,
        .source_y = 0,
        .source_width = 0,
        .source_height = 0,
        .columns = cols,
        .rows = rows,
        .z = 0,
    };
    storage.addPlacement(io, alloc, screen, id, 0, placement) catch {
        placement.deinit(screen);
        return;
    };

    if (no_cursor_move) {
        screen.cursor.pending_wrap = false;
    } else {
        for (0..rows) |_| {
            t.index() catch break;
        }
        screen.cursor.pending_wrap = false;
        screen.cursorHorizontalAbsolute(0);
    }
    rememberLumaSlot(storage, client_id, id);
}

fn acquireDirectBuf(
    storage: *ImageStorage,
    t: *Terminal,
    client_id: u32,
    cols: u32,
    rows: u32,
    layout: LumaLayout,
    expected_total: usize,
) ?[]u8 {
    if (storage.luma_direct_buf.len == expected_total) return storage.luma_direct_buf;
    if (t.modes.get(.synchronized_output)) return null;
    const internal_id = resolveLumaSlot(storage, client_id) orelse return null;
    const img = storage.images.getPtr(internal_id) orelse return null;
    const expected_width: u32 = switch (layout) {
        .dots_2x4 => cols * 2,
        .symbols_1x2 => cols,
        .bitmap => return null,
    };
    const expected_height: u32 = switch (layout) {
        .dots_2x4 => rows * 4,
        .symbols_1x2 => rows * 2,
        .bitmap => return null,
    };
    const expected_format = switch (layout) {
        .dots_2x4 => @import("../kitty/graphics_command.zig").Transmission.Format.rgb,
        .symbols_1x2 => @import("../kitty/graphics_command.zig").Transmission.Format.rgba,
        .bitmap => return null,
    };
    if (img.width != expected_width or img.height != expected_height or
        img.format != expected_format or img.metadata.luma_layout != @backingInt(layout) or
        img.luma_prev_data.len != expected_total)
    {
        return null;
    }
    if (img.luma_prev_registered) {
        dotRegUnregister(img.luma_prev_gen);
        img.luma_prev_registered = false;
    }
    const buf = img.luma_prev_data;
    img.luma_prev_data = &.{};
    img.luma_prev_gen = 0;
    if (storage.luma_direct_buf.len > 0) {
        t.screens.active.alloc.free(storage.luma_direct_buf);
    }
    storage.luma_direct_buf = buf;
    return buf;
}

fn updateLumaFrameDirect(
    io: std.Io,
    alloc: std.mem.Allocator,
    t: *Terminal,
    client_id: u32,
    cols: u32,
    rows: u32,
    layout: LumaLayout,
    bg_scale_opt: ?u8,
    dot_radius_opt: ?u8,
    hdr_peak_opt: ?u8,
    effects_opt: ?u8,
    expected_total: usize,
) void {
    const screen = t.screens.active;
    const storage = &screen.kitty_images;
    const dest = storage.luma_direct_buf;
    if (dest.len != expected_total or !validLumaBytes(layout, dest)) return;
    const internal_id = resolveLumaSlot(storage, client_id) orelse return;
    const img = storage.images.getPtr(internal_id) orelse return;
    const expected_width: u32 = switch (layout) {
        .dots_2x4 => cols * 2,
        .symbols_1x2 => cols,
        .bitmap => return,
    };
    const expected_height: u32 = switch (layout) {
        .dots_2x4 => rows * 4,
        .symbols_1x2 => rows * 2,
        .bitmap => return,
    };
    const expected_format = switch (layout) {
        .dots_2x4 => @import("../kitty/graphics_command.zig").Transmission.Format.rgb,
        .symbols_1x2 => @import("../kitty/graphics_command.zig").Transmission.Format.rgba,
        .bitmap => return,
    };
    const old_bytes_const: []const u8 = switch (img.data) {
        .complete => |bytes| bytes,
        .pending => &.{},
    };
    if (img.width != expected_width or img.height != expected_height or
        img.format != expected_format or img.metadata.luma_layout != @backingInt(layout) or
        img.data.len() != expected_total)
    {
        return;
    }

    storage.luma_direct_buf = &.{};
    const held = t.modes.get(.synchronized_output);
    if (!held) drainHeldBuffers(storage, alloc);

    const old_bytes: []u8 = @constCast(old_bytes_const);
    const old_gen = img.generation;
    const old_reg = img.luma_registered;

    if (held and old_reg and storage.luma_held.items.len < luma_held_max) {
        storage.luma_held.append(alloc, .{
            .gen = old_gen,
            .data = old_bytes,
            .registered = true,
        }) catch {
            dotRegUnregister(old_gen);
            alloc.free(old_bytes);
        };
    } else {
        if (img.luma_prev_data.len > 0) {
            if (img.luma_prev_registered) {
                dotRegUnregister(img.luma_prev_gen);
                img.luma_prev_registered = false;
            }
            alloc.free(img.luma_prev_data);
        }
        img.luma_prev_data = old_bytes;
        img.luma_prev_gen = old_gen;
        img.luma_prev_registered = old_reg;
    }

    img.data = .{ .complete = dest };
    img.luma_registered = false;
    if (bg_scale_opt) |bg| img.luma_bg_scale = bg;
    if (dot_radius_opt) |dr| img.luma_dot_radius = dr;
    if (hdr_peak_opt) |peak| img.luma_hdr_peak = peak;
    if (effects_opt) |effect_bits| img.luma_effects = effect_bits;
    storage.markImageContentChanged(io, img);
    rememberLumaSlot(storage, client_id, internal_id);
}

fn updateLumaFrame(
    io: std.Io,
    alloc: std.mem.Allocator,
    t: *Terminal,
    client_id: u32,
    cols: u32,
    rows: u32,
    layout: LumaLayout,
    bg_scale_opt: ?u8,
    dot_radius_opt: ?u8,
    hdr_peak_opt: ?u8,
    effects_opt: ?u8,
    transmitted: []const u8,
    expected_total: usize,
    compressed: bool,
) void {
    const screen = t.screens.active;
    const storage = &screen.kitty_images;
    const internal_id = resolveLumaSlot(storage, client_id) orelse return;
    const img = storage.images.getPtr(internal_id) orelse return;
    const expected_width: u32 = switch (layout) {
        .dots_2x4 => cols * 2,
        .symbols_1x2 => cols,
        .bitmap => return,
    };
    const expected_height: u32 = switch (layout) {
        .dots_2x4 => rows * 4,
        .symbols_1x2 => rows * 2,
        .bitmap => return,
    };
    const expected_format = switch (layout) {
        .dots_2x4 => @import("../kitty/graphics_command.zig").Transmission.Format.rgb,
        .symbols_1x2 => @import("../kitty/graphics_command.zig").Transmission.Format.rgba,
        .bitmap => return,
    };
    const old_bytes_const: []const u8 = switch (img.data) {
        .complete => |bytes| bytes,
        .pending => &.{},
    };
    if (img.width != expected_width or img.height != expected_height or
        img.format != expected_format or img.metadata.luma_layout != @backingInt(layout) or
        img.data.len() != expected_total)
    {
        return;
    }

    const held = t.modes.get(.synchronized_output);
    if (!held) drainHeldBuffers(storage, alloc);

    var dest: []u8 = undefined;
    var reused_prev = false;
    if (!held and img.luma_prev_data.len == expected_total) {
        if (img.luma_prev_registered) {
            dotRegUnregister(img.luma_prev_gen);
            img.luma_prev_registered = false;
        }
        dest = img.luma_prev_data;
        img.luma_prev_data = &.{};
        img.luma_prev_gen = 0;
        reused_prev = true;
    } else {
        dest = alloc.alloc(u8, expected_total) catch return;
    }

    if (!decodeLumaInto(storage, alloc, transmitted, dest, compressed) or
        !validLumaBytes(layout, dest))
    {
        if (reused_prev or img.luma_prev_data.len == 0) {
            img.luma_prev_data = dest;
            img.luma_prev_gen = 0;
            img.luma_prev_registered = false;
        } else {
            alloc.free(dest);
        }
        return;
    }

    const old_bytes: []u8 = @constCast(old_bytes_const);
    const old_gen = img.generation;
    const old_reg = img.luma_registered;

    if (held and old_reg and storage.luma_held.items.len < luma_held_max) {
        storage.luma_held.append(alloc, .{
            .gen = old_gen,
            .data = old_bytes,
            .registered = true,
        }) catch {
            dotRegUnregister(old_gen);
            alloc.free(old_bytes);
        };
    } else {
        if (img.luma_prev_data.len > 0) {
            if (img.luma_prev_registered) {
                dotRegUnregister(img.luma_prev_gen);
                img.luma_prev_registered = false;
            }
            alloc.free(img.luma_prev_data);
        }
        img.luma_prev_data = old_bytes;
        img.luma_prev_gen = old_gen;
        img.luma_prev_registered = old_reg;
    }

    img.data = .{ .complete = dest };
    img.luma_registered = false;
    if (bg_scale_opt) |bg| img.luma_bg_scale = bg;
    if (dot_radius_opt) |dr| img.luma_dot_radius = dr;
    if (hdr_peak_opt) |peak| img.luma_hdr_peak = peak;
    if (effects_opt) |effect_bits| img.luma_effects = effect_bits;
    storage.markImageContentChanged(io, img);
    rememberLumaSlot(storage, client_id, internal_id);
}

pub fn isBrailleInk(base: u21, codepoint: u21) bool {
    return base >= 0x2800 and base <= 0x28ff and codepoint >= ink_codepoint_base and codepoint <= ink_codepoint_base + 0xffff;
}

fn holdsBrailleInk(base: u21, extra: []const u21) bool {
    if (extra.len < ink_codepoints) return false;
    for (extra[0..ink_codepoints]) |codepoint| {
        if (!isBrailleInk(base, codepoint)) return false;
    }
    return true;
}

fn packBrailleInk(source: []const u8, stride: usize) [ink_codepoints]u21 {
    var packed_ink: [ink_codepoints]u21 = undefined;
    for (0..4) |line| {
        const dots = source[line * stride ..][0..6];
        for (0..3) |pair| {
            packed_ink[line * 3 + pair] = ink_codepoint_base +
                (@as(u21, dots[pair * 2]) << 8 | dots[pair * 2 + 1]);
        }
    }
    return packed_ink;
}

fn inkBraille(
    alloc: std.mem.Allocator,
    t: *Terminal,
    cols: u32,
    rows: u32,
    transmitted: []const u8,
    expected_total: usize,
    compressed: bool,
) void {
    const screen = t.screens.active;
    const storage = &screen.kitty_images;
    var bytes = transmitted;
    if (compressed) {
        storage.luma_ink_buf.clearRetainingCapacity();
        storage.luma_ink_buf.ensureTotalCapacity(alloc, expected_total) catch return;
        storage.luma_ink_buf.items.len = expected_total;
        if (!decodeLumaInto(storage, alloc, transmitted, storage.luma_ink_buf.items, true)) return;
        bytes = storage.luma_ink_buf.items;
    }
    if (bytes.len != expected_total) return;

    const left: usize = screen.cursor.x;
    const top: usize = screen.cursor.y;
    if (left >= t.cols or top >= t.rows) return;
    const width = @min(@as(usize, cols), @as(usize, t.cols) - left);
    const height = @min(@as(usize, rows), @as(usize, t.rows) - top);
    const stride = @as(usize, cols) * 6;
    for (0..height) |line| {
        const source = bytes[line * 4 * stride ..][0 .. 4 * stride];
        if (!inkBrailleRow(screen, @intCast(top + line), left, width, source, stride)) return;
    }
}

fn inkBrailleRow(
    screen: *Screen,
    y: u32,
    left: usize,
    width: usize,
    source: []const u8,
    stride: usize,
) bool {
    var pin = screen.pages.pin(.{ .active = .{ .y = y } }) orelse return false;
    var page: *Page = pin.node.page();
    var row = pin.rowAndCell().row;
    var cells = page.getCells(row);
    for (0..width) |x| {
        if (left + x >= cells.len) break;
        var cell = &cells[left + x];
        const base = cell.codepoint();
        if (base < 0x2800 or base > 0x28ff) continue;
        const ink = packBrailleInk(source[x * 6 ..], stride);
        if (cell.hasGrapheme()) {
            const held = page.lookupGrapheme(cell).?;
            if (holdsBrailleInk(base, held)) {
                if (!std.mem.eql(u21, held[0..ink_codepoints], &ink)) {
                    @memcpy(held[0..ink_codepoints], &ink);
                    row.dirty = true;
                }
                continue;
            }
            page.clearGrapheme(cell);
        }
        row.dirty = true;
        while (true) {
            page.setGraphemes(row, cell, &ink) catch {
                _ = screen.increaseCapacity(pin.node, .grapheme_bytes) catch return false;
                pin = screen.pages.pin(.{ .active = .{ .y = y } }) orelse return false;
                page = pin.node.page();
                row = pin.rowAndCell().row;
                cells = page.getCells(row);
                cell = &cells[left + x];
                continue;
            };
            break;
        }
    }
    return true;
}

const LumaAudioOp = enum {
    open,
    data,
    pause,
    resume_,
    flush,
    close,
    vol,
};

const b64_valid_table: [256]bool = blk: {
    var table: [256]bool = @splat(false);
    for ('A'..'Z' + 1) |c| table[c] = true;
    for ('a'..'z' + 1) |c| table[c] = true;
    for ('0'..'9' + 1) |c| table[c] = true;
    table['+'] = true;
    table['/'] = true;
    break :blk table;
};

fn isValidBase64Payload(payload: []const u8) bool {
    if (payload.len == 0 or payload.len > 90000 or (payload.len & 3) != 0) return false;
    var body_len = payload.len;
    if (payload[body_len - 1] == '=') {
        body_len -= 1;
        if (payload[body_len - 1] == '=') {
            body_len -= 1;
        }
    }
    for (payload[0..body_len]) |ch| {
        if (!b64_valid_table[ch]) return false;
    }
    return true;
}

fn validateHapticApc(rest: []const u8) bool {
    if (rest.len == 0 or rest.len > 64) return false;
    var d_seen = false;
    var s_seen = false;
    var k_seen = false;
    var iter = std.mem.splitScalar(u8, rest, ',');
    while (iter.next()) |token| {
        if (token.len < 3 or token.len > 11 or token[1] != '=') return false;
        const val = token[2..];
        switch (token[0]) {
            'd' => {
                if (d_seen) return false;
                const v = parseStrictU32(val) orelse return false;
                if (v > 200) return false;
                d_seen = true;
            },
            's' => {
                if (s_seen) return false;
                const v = parseStrictU32(val) orelse return false;
                if (v < 1 or v > 255) return false;
                s_seen = true;
            },
            'k' => {
                if (k_seen) return false;
                const v = parseStrictU32(val) orelse return false;
                if (v > 4) return false;
                k_seen = true;
            },
            else => return false,
        }
    }
    return d_seen;
}

fn acceptAudioApc(state: *MediaState, rest: []const u8) bool {
    const semi = std.mem.indexOfScalar(u8, rest, ';');
    const header = if (semi) |pos| rest[0..pos] else rest;
    const has_semi = semi != null;
    const b64_payload = if (semi) |pos| rest[pos + 1 ..] else "";
    if (header.len == 0 or header.len > 128) return false;

    var op_opt: ?LumaAudioOp = null;
    var id_opt: ?u32 = null;
    var rate_opt: ?u32 = null;
    var ch_opt: ?u32 = null;
    var fmt_seen = false;
    var vol_opt: ?u32 = null;
    var z_opt: ?bool = null;

    var iter = std.mem.splitScalar(u8, header, ',');
    while (iter.next()) |token| {
        if (token.len < 3 or token.len > 11 or token[1] != '=') return false;
        const val = token[2..];
        switch (token[0]) {
            'o' => {
                if (op_opt != null) return false;
                if (std.mem.eql(u8, val, "open")) {
                    op_opt = .open;
                } else if (std.mem.eql(u8, val, "data")) {
                    op_opt = .data;
                } else if (std.mem.eql(u8, val, "pause")) {
                    op_opt = .pause;
                } else if (std.mem.eql(u8, val, "resume")) {
                    op_opt = .resume_;
                } else if (std.mem.eql(u8, val, "flush")) {
                    op_opt = .flush;
                } else if (std.mem.eql(u8, val, "close")) {
                    op_opt = .close;
                } else if (std.mem.eql(u8, val, "vol")) {
                    op_opt = .vol;
                } else {
                    return false;
                }
            },
            'i' => {
                if (id_opt != null) return false;
                const v = parseStrictU32(val) orelse return false;
                if (v > 65535) return false;
                id_opt = v;
            },
            'r' => {
                if (rate_opt != null) return false;
                const v = parseStrictU32(val) orelse return false;
                if (v < 8000 or v > 48000) return false;
                rate_opt = v;
            },
            'c' => {
                if (ch_opt != null) return false;
                const v = parseStrictU32(val) orelse return false;
                if (v != 1 and v != 2) return false;
                ch_opt = v;
            },
            'f' => {
                if (fmt_seen or !std.mem.eql(u8, val, "s16le")) return false;
                fmt_seen = true;
            },
            'v' => {
                if (vol_opt != null) return false;
                const v = parseStrictU32(val) orelse return false;
                if (v > 100) return false;
                vol_opt = v;
            },
            'z' => {
                if (z_opt != null or val.len != 1) return false;
                if (val[0] == '0') {
                    z_opt = false;
                } else if (val[0] == '1') {
                    z_opt = true;
                } else {
                    return false;
                }
            },
            else => return false,
        }
    }

    const op = op_opt orelse return false;
    const id = id_opt orelse return false;
    const valid = switch (op) {
        .open => !has_semi and id >= 1 and rate_opt != null and ch_opt != null and fmt_seen and z_opt == null,
        .data => has_semi and id >= 1 and rate_opt == null and ch_opt == null and !fmt_seen and vol_opt == null and isValidBase64Payload(b64_payload),
        .pause, .resume_, .flush => !has_semi and id >= 1 and rate_opt == null and ch_opt == null and !fmt_seen and vol_opt == null and z_opt == null,
        .close => !has_semi and rate_opt == null and ch_opt == null and !fmt_seen and vol_opt == null and z_opt == null,
        .vol => !has_semi and id >= 1 and vol_opt != null and rate_opt == null and ch_opt == null and !fmt_seen and z_opt == null,
    };
    if (valid and op != .data and op != .flush) state.change(op, id, rate_opt, ch_opt, vol_opt);
    return valid;
}

fn acceptScaleApc(state: *MediaState, body: []const u8) bool {
    if (body.len < 3 or body.len > 20) return false;
    var c_seen = false;
    var c_max = false;
    var c_val: u32 = 0;
    var d_seen = false;
    var d_val: i32 = 0;
    var p_seen = false;
    var p_val: bool = false;
    var it = std.mem.splitScalar(u8, body, ',');
    while (it.next()) |tok| {
        if (tok.len < 3 or tok[1] != '=') return false;
        const key = tok[0];
        const val = tok[2..];
        switch (key) {
            'c' => {
                if (c_seen) return false;
                c_seen = true;
                if (std.mem.eql(u8, val, "max")) {
                    c_max = true;
                } else {
                    const cols = parseStrictU32(val) orelse return false;
                    if (cols != 0 and (cols < 16 or cols > 400)) return false;
                    c_val = cols;
                }
            },
            'p' => {
                if (p_seen or val.len != 1) return false;
                if (val[0] == '0') {
                    p_val = false;
                } else if (val[0] == '1') {
                    p_val = true;
                } else {
                    return false;
                }
                p_seen = true;
            },
            'd' => {
                if (d_seen or val.len == 0 or val.len > 3) return false;
                var neg = false;
                var digits = val;
                if (digits[0] == '-') {
                    neg = true;
                    digits = digits[1..];
                } else if (digits[0] == '+') {
                    digits = digits[1..];
                }
                const mag = parseStrictU32(digits) orelse return false;
                if (mag == 0 or mag > 16) return false;
                d_val = if (neg) -@as(i32, @intCast(mag)) else @as(i32, @intCast(mag));
                d_seen = true;
            },
            else => return false,
        }
    }
    if (c_seen == d_seen) return false;
    if (c_seen) {
        if (c_max) {
            if (p_seen) return false;
            state.scale_cols = 0xfffe;
            state.scale_delta = 0;
            return true;
        }
        if (c_val == 0) {
            if (p_seen) return false;
            state.scale_cols = 0;
            state.scale_delta = 0;
            return true;
        }
        state.scale_cols = @as(u16, @intCast(c_val)) | (if (p_val) @as(u16, 0x8000) else @as(u16, 0));
        state.scale_delta = 0;
        return true;
    }
    if (p_seen) return false;
    const next: i32 = std.math.clamp(@as(i32, state.scale_delta) + d_val, -256, 256);
    if (state.scale_cols == 0) state.scale_cols = 0xffff;
    state.scale_delta = @intCast(next);
    return true;
}

pub fn executeApc(
    io: std.Io,
    alloc: std.mem.Allocator,
    t: *Terminal,
    payload: *const LumaApcPayload,
) ?[]const u8 {
    if (payload.invalid) {
        cancelActive(alloc, t);
        return null;
    }

    const raw = payload.raw;
    if (std.mem.startsWith(u8, raw, "v=1,a=o,")) {
        for ([_][]const u8{ "m=landscape", "m=portrait", "m=auto", "m=toggle" }) |mode| {
            if (std.mem.eql(u8, raw[8..], mode)) return raw;
        }
        return null;
    }
    if (std.mem.startsWith(u8, raw, "v=1,a=k,i=")) {
        if (raw.len > 20) return null;
        const serial = parseStrictU32(raw[10..]) orelse return null;
        return if (serial > 0 and serial <= 0x7fffffff) raw else null;
    }
    if (std.mem.startsWith(u8, raw, "v=1,a=m,")) {
        if (std.mem.eql(u8, raw[8..], "e=1") or std.mem.eql(u8, raw[8..], "e=0")) {
            t.luma_media.raw_touch = raw[10] == '1';
            return raw;
        }
        return null;
    }
    if (std.mem.startsWith(u8, raw, "v=1,a=v,")) {
        return if (validateHapticApc(raw[8..])) raw else null;
    }
    if (std.mem.startsWith(u8, raw, "v=1,a=a,")) {
        return if (acceptAudioApc(&t.luma_media, raw[8..])) raw else null;
    }
    if (std.mem.startsWith(u8, raw, "v=1,a=s,")) {
        return if (acceptScaleApc(&t.luma_media, raw[8..])) raw else null;
    }
    const semi = std.mem.indexOfScalar(u8, raw, ';');
    const header = if (semi) |pos| raw[0..pos] else raw;
    const b64_payload = if (semi) |pos| raw[pos + 1 ..] else "";
    if (header.len == 0) {
        cancelActive(alloc, t);
        return null;
    }

    var version: ?u32 = null;
    var action: ?LumaAction = null;
    var block_id: ?u32 = null;
    var cols_opt: ?u32 = null;
    var rows_opt: ?u32 = null;
    var layout_opt: ?LumaLayout = null;
    var seq_opt: ?u32 = null;
    var total_opt: ?u32 = null;
    var more_opt: ?bool = null;
    var compressed_opt: ?bool = null;
    var no_cursor_move_opt: ?bool = null;
    var bg_scale_opt: ?u8 = null;
    var dot_radius_opt: ?u8 = null;
    var hdr_peak_opt: ?u8 = null;
    var effects_opt: ?u8 = null;

    var iter = std.mem.splitScalar(u8, header, ',');
    while (iter.next()) |token| {
        if (token.len < 3 or token[1] != '=') {
            cancelActive(alloc, t);
            return null;
        }
        const key = token[0];
        const val = token[2..];
        switch (key) {
            'v' => {
                if (version != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                version = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
            },
            'a' => {
                if (action != null or val.len != 1) {
                    cancelActive(alloc, t);
                    return null;
                }
                action = switch (val[0]) {
                    'q' => .query,
                    't' => .transmit,
                    'f' => .frame,
                    'p' => .ink,
                    'c' => .cancel,
                    else => {
                        cancelActive(alloc, t);
                        return null;
                    },
                };
            },
            'i' => {
                if (block_id != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                block_id = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
            },
            'c' => {
                if (cols_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                cols_opt = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
            },
            'r' => {
                if (rows_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                rows_opt = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
            },
            'l' => {
                if (layout_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                if (std.mem.eql(u8, val, "2x4")) {
                    layout_opt = .dots_2x4;
                } else if (std.mem.eql(u8, val, "1x2")) {
                    layout_opt = .symbols_1x2;
                } else {
                    cancelActive(alloc, t);
                    return null;
                }
            },
            'n' => {
                if (seq_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                seq_opt = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
            },
            't' => {
                if (total_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                total_opt = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
            },
            'm' => {
                if (more_opt != null or val.len != 1) {
                    cancelActive(alloc, t);
                    return null;
                }
                if (val[0] == '0') {
                    more_opt = false;
                } else if (val[0] == '1') {
                    more_opt = true;
                } else {
                    cancelActive(alloc, t);
                    return null;
                }
            },
            'z' => {
                if (compressed_opt != null or val.len != 1) {
                    cancelActive(alloc, t);
                    return null;
                }
                if (val[0] == '0') {
                    compressed_opt = false;
                } else if (val[0] == '1') {
                    compressed_opt = true;
                } else {
                    cancelActive(alloc, t);
                    return null;
                }
            },
            'C' => {
                if (no_cursor_move_opt != null or val.len != 1) {
                    cancelActive(alloc, t);
                    return null;
                }
                if (val[0] == '0') {
                    no_cursor_move_opt = false;
                } else if (val[0] == '1') {
                    no_cursor_move_opt = true;
                } else {
                    cancelActive(alloc, t);
                    return null;
                }
            },
            'b' => {
                if (bg_scale_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                const v = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
                if (v > 64) {
                    cancelActive(alloc, t);
                    return null;
                }
                bg_scale_opt = @intCast(v);
            },
            'd' => {
                if (dot_radius_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                const v = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
                if (v != 0 and (v < 20 or v > 50)) {
                    cancelActive(alloc, t);
                    return null;
                }
                dot_radius_opt = @intCast(v);
            },
            'h' => {
                if (hdr_peak_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                const v = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
                if (v != 0 and (v < 12 or v > 80)) {
                    cancelActive(alloc, t);
                    return null;
                }
                hdr_peak_opt = @intCast(v);
            },
            'e' => {
                if (effects_opt != null) {
                    cancelActive(alloc, t);
                    return null;
                }
                const v = parseStrictU32(val) orelse {
                    cancelActive(alloc, t);
                    return null;
                };
                if (v > 15) {
                    cancelActive(alloc, t);
                    return null;
                }
                effects_opt = @intCast(v);
            },
            else => {
                cancelActive(alloc, t);
                return null;
            },
        }
    }

    if (version == null or version.? != 1 or action == null) {
        cancelActive(alloc, t);
        return null;
    }

    const storage = &t.screens.active.kitty_images;
    switch (action.?) {
        .query => {
            if (block_id != null or cols_opt != null or rows_opt != null or
                layout_opt != null or seq_opt != null or total_opt != null or
                more_opt != null or compressed_opt != null or
                no_cursor_move_opt != null or bg_scale_opt != null or
                dot_radius_opt != null or hdr_peak_opt != null or
                effects_opt != null or b64_payload.len != 0)
            {
                if (no_cursor_move_opt != null or bg_scale_opt != null or dot_radius_opt != null or
                    hdr_peak_opt != null or effects_opt != null)
                {
                    cancelActive(alloc, t);
                }
                return null;
            }
            if (!storage.enabled()) return null;
            return luma_query_reply;
        },
        .cancel => {
            if (cols_opt != null or rows_opt != null or layout_opt != null or
                seq_opt != null or total_opt != null or more_opt != null or
                compressed_opt != null or no_cursor_move_opt != null or
                bg_scale_opt != null or dot_radius_opt != null or
                hdr_peak_opt != null or effects_opt != null or b64_payload.len != 0)
            {
                cancelActive(alloc, t);
                return null;
            }
            if (storage.luma_loading) |loading| {
                if (block_id == null or block_id.? == 0 or block_id.? == loading.block_id) {
                    storage.luma_loading = null;
                    storage.luma_load_buf.clearRetainingCapacity();
                }
            }
            return null;
        },
        .transmit, .frame, .ink => {
            if (!storage.enabled()) {
                cancelActive(alloc, t);
                return null;
            }
            const id_val = block_id orelse {
                cancelActive(alloc, t);
                return null;
            };
            const seq = seq_opt orelse {
                cancelActive(alloc, t);
                return null;
            };
            const more = more_opt orelse {
                cancelActive(alloc, t);
                return null;
            };
            const frame_update = action.? == .frame;
            const ink_update = action.? == .ink;
            if (id_val == 0 or seq > luma_max_chunks or
                ((frame_update or ink_update or seq > 0) and no_cursor_move_opt != null) or
                ((ink_update or seq > 0) and (bg_scale_opt != null or dot_radius_opt != null or
                    hdr_peak_opt != null or effects_opt != null)))
            {
                cancelActive(alloc, t);
                return null;
            }

            const decoder = std.base64.standard.Decoder;
            const decoded_len = decoder.calcSizeForSlice(b64_payload) catch {
                cancelActive(alloc, t);
                return null;
            };

            if (seq == 0) {
                cancelActive(alloc, t);
                const cols = cols_opt orelse return null;
                const rows = rows_opt orelse return null;
                const layout = layout_opt orelse return null;
                const total = total_opt orelse return null;
                const compressed = compressed_opt orelse false;
                const no_cursor_move = no_cursor_move_opt orelse false;
                if (cols == 0 or rows == 0 or cols > luma_max_dim or rows > luma_max_dim) return null;
                if (ink_update and layout != .dots_2x4) return null;

                const bytes_per_cell: usize = switch (layout) {
                    .dots_2x4 => 24,
                    .symbols_1x2 => 8,
                    .bitmap => return null,
                };
                const cells = std.math.mul(usize, cols, rows) catch return null;
                const expected_total = std.math.mul(usize, cells, bytes_per_cell) catch return null;
                if (expected_total == 0 or expected_total != total) return null;
                if (expected_total > luma_max_block_bytes or expected_total > storage.total_limit) return null;
                const transmitted_limit = expected_total + (if (compressed) (expected_total >> 3) + 4096 else 0);
                if (decoded_len > transmitted_limit) return null;

                if (!more) {
                    if (frame_update and !compressed and decoded_len == expected_total) {
                        if (acquireDirectBuf(storage, t, id_val, cols, rows, layout, expected_total)) |dbuf| {
                            if (decodeBase64Strict(dbuf, b64_payload)) {
                                updateLumaFrameDirect(io, alloc, t, id_val, cols, rows, layout, bg_scale_opt, dot_radius_opt, hdr_peak_opt, effects_opt, expected_total);
                            }
                            return null;
                        }
                    }
                    storage.luma_load_buf.clearRetainingCapacity();
                    if (decoded_len > 0) {
                        storage.luma_load_buf.ensureTotalCapacity(alloc, decoded_len) catch return null;
                        storage.luma_load_buf.items.len = decoded_len;
                        if (!decodeBase64Strict(storage.luma_load_buf.items, b64_payload)) {
                            storage.luma_load_buf.clearRetainingCapacity();
                            return null;
                        }
                    }
                    const transmitted = storage.luma_load_buf.items;
                    if (ink_update) {
                        inkBraille(alloc, t, cols, rows, transmitted, expected_total, compressed);
                    } else if (frame_update) {
                        updateLumaFrame(io, alloc, t, id_val, cols, rows, layout, bg_scale_opt, dot_radius_opt, hdr_peak_opt, effects_opt, transmitted, expected_total, compressed);
                    } else {
                        commitLumaBlock(io, alloc, t, id_val, cols, rows, layout, no_cursor_move, bg_scale_opt orelse 0, dot_radius_opt orelse 0, hdr_peak_opt orelse 0, effects_opt orelse 0, transmitted, expected_total, compressed);
                    }
                    storage.luma_load_buf.clearRetainingCapacity();
                    return null;
                }

                storage.luma_load_buf.clearRetainingCapacity();
                if (frame_update and !compressed) {
                    if (acquireDirectBuf(storage, t, id_val, cols, rows, layout, expected_total)) |dbuf| {
                        if (decoded_len > 0) {
                            if (!decodeBase64Strict(dbuf[0..decoded_len], b64_payload)) return null;
                        }
                        storage.luma_loading = .{
                            .block_id = id_val,
                            .cols = cols,
                            .rows = rows,
                            .layout = layout,
                            .expected_total = expected_total,
                            .next_seq = 1,
                            .frame_update = true,
                            .compressed = false,
                            .no_cursor_move = no_cursor_move,
                            .direct_mode = true,
                            .direct_len = decoded_len,
                            .bg_scale = bg_scale_opt,
                            .dot_radius = dot_radius_opt,
                            .hdr_peak = hdr_peak_opt,
                            .effects = effects_opt,
                        };
                        return null;
                    }
                }
                const reserve_bytes = @max(decoded_len, expected_total);
                storage.luma_load_buf.ensureTotalCapacity(alloc, reserve_bytes) catch return null;
                if (decoded_len > 0) {
                    storage.luma_load_buf.items.len = decoded_len;
                    if (!decodeBase64Strict(storage.luma_load_buf.items, b64_payload)) {
                        storage.luma_load_buf.clearRetainingCapacity();
                        return null;
                    }
                }
                storage.luma_loading = .{
                    .block_id = id_val,
                    .cols = cols,
                    .rows = rows,
                    .layout = layout,
                    .expected_total = expected_total,
                    .next_seq = 1,
                    .frame_update = frame_update,
                    .ink_update = ink_update,
                    .compressed = compressed,
                    .no_cursor_move = no_cursor_move,
                    .bg_scale = bg_scale_opt,
                    .dot_radius = dot_radius_opt,
                    .hdr_peak = hdr_peak_opt,
                    .effects = effects_opt,
                };
                return null;
            }

            const loading = &(storage.luma_loading orelse return null);
            if (loading.block_id != id_val or loading.next_seq != seq or
                loading.frame_update != frame_update or loading.ink_update != ink_update)
            {
                cancelActive(alloc, t);
                return null;
            }
            if (cols_opt) |c| if (c != loading.cols) {
                cancelActive(alloc, t);
                return null;
            };
            if (rows_opt) |r| if (r != loading.rows) {
                cancelActive(alloc, t);
                return null;
            };
            if (layout_opt) |l| if (l != loading.layout) {
                cancelActive(alloc, t);
                return null;
            };
            if (total_opt) |tot| if (tot != loading.expected_total) {
                cancelActive(alloc, t);
                return null;
            };
            if (compressed_opt) |z| if (z != loading.compressed) {
                cancelActive(alloc, t);
                return null;
            };

            if (loading.direct_mode) {
                if (storage.luma_direct_buf.len != loading.expected_total) {
                    cancelActive(alloc, t);
                    return null;
                }
                const remaining = loading.expected_total - loading.direct_len;
                if (decoded_len > remaining) {
                    cancelActive(alloc, t);
                    return null;
                }
                if (decoded_len > 0) {
                    const start = loading.direct_len;
                    if (!decodeBase64Strict(storage.luma_direct_buf[start .. start + decoded_len], b64_payload)) {
                        cancelActive(alloc, t);
                        return null;
                    }
                    loading.direct_len = start + decoded_len;
                }
                loading.next_seq = std.math.add(u32, loading.next_seq, 1) catch {
                    cancelActive(alloc, t);
                    return null;
                };
                if (more) return null;
                const done_load = loading.*;
                storage.luma_loading = null;
                if (done_load.direct_len == done_load.expected_total) {
                    updateLumaFrameDirect(io, alloc, t, id_val, done_load.cols, done_load.rows, done_load.layout, done_load.bg_scale, done_load.dot_radius, done_load.hdr_peak, done_load.effects, done_load.expected_total);
                }
                return null;
            }

            const transmitted_limit = loading.expected_total +
                (if (loading.compressed) (loading.expected_total >> 3) + 4096 else 0);
            const remaining = transmitted_limit - storage.luma_load_buf.items.len;
            if (decoded_len > remaining) {
                cancelActive(alloc, t);
                return null;
            }
            if (decoded_len > 0) {
                storage.luma_load_buf.ensureUnusedCapacity(alloc, decoded_len) catch {
                    cancelActive(alloc, t);
                    return null;
                };
                const start = storage.luma_load_buf.items.len;
                storage.luma_load_buf.items.len = start + decoded_len;
                if (!decodeBase64Strict(storage.luma_load_buf.items[start..], b64_payload)) {
                    cancelActive(alloc, t);
                    return null;
                }
            }
            loading.next_seq = std.math.add(u32, loading.next_seq, 1) catch {
                cancelActive(alloc, t);
                return null;
            };
            if (more) return null;

            const done_load = loading.*;
            storage.luma_loading = null;
            const transmitted = storage.luma_load_buf.items;
            if (done_load.ink_update) {
                inkBraille(alloc, t, done_load.cols, done_load.rows, transmitted, done_load.expected_total, done_load.compressed);
            } else if (done_load.frame_update) {
                updateLumaFrame(io, alloc, t, id_val, done_load.cols, done_load.rows, done_load.layout, done_load.bg_scale, done_load.dot_radius, done_load.hdr_peak, done_load.effects, transmitted, done_load.expected_total, done_load.compressed);
            } else {
                commitLumaBlock(io, alloc, t, id_val, done_load.cols, done_load.rows, done_load.layout, done_load.no_cursor_move, done_load.bg_scale orelse 0, done_load.dot_radius orelse 0, done_load.hdr_peak orelse 0, done_load.effects orelse 0, transmitted, done_load.expected_total, done_load.compressed);
            }
            storage.luma_load_buf.clearRetainingCapacity();
            return null;
        },
    }
}

pub fn imageLayout(handle: terminal.Terminal, image_id: u32) callconv(lib.calling_conv) c_int {
    const t = terminal.zigTerminal(handle) orelse return -1;
    const screen = t.screens.active;
    const storage = &screen.kitty_images;
    if (!t.modes.get(.synchronized_output) and storage.luma_held.items.len > 0) {
        drainHeldBuffers(storage, screen.alloc);
    }
    const img = storage.images.getPtr(image_id) orelse return -1;
    if (img.metadata.luma_layout == @backingInt(LumaLayout.dots_2x4)) {
        const bytes = switch (img.data) {
            .complete => |b| b,
            .pending => return -1,
        };
        const expected = @as(u64, img.width) * @as(u64, img.height) * 3;
        if (img.width < 2 or img.height < 4 or img.width > luma_max_dim or img.height > luma_max_dim or
            bytes.len != expected or img.generation == 0)
        {
            return -1;
        }
        dotRegUpsert(img.generation, bytes.ptr, bytes.len, img.width, img.height);
        img.luma_registered = true;
    }
    return @as(c_int, img.metadata.luma_layout) |
        (@as(c_int, img.luma_effects & 0x0F) << 4) |
        (@as(c_int, img.luma_bg_scale) << 8) |
        (@as(c_int, img.luma_dot_radius) << 16) |
        (@as(c_int, img.luma_hdr_peak & 0x7F) << 24);
}
const names = .{ "cursor_keys", "reverse_colors", "origin", "wraparound", "cursor_visible", "keypad_keys", "mouse_event_normal", "mouse_event_button", "focus_event", "mouse_format_sgr", "bracketed_paste", "enable_left_and_right_margin", "mouse_event_any", "mouse_format_sgr_pixels" };
const bits = .{ 1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 8192, 16384 };
fn flags(values: modes.ModePacked) i32 {
    var result: i32 = 0;
    inline for (names, bits) |name, bit| {
        if (@field(values, name)) result |= bit;
    }
    return result;
}
fn color(value: Style.Color, default: i32) i32 {
    return switch (value.value()) {
        .none => default,
        .palette => |index| index,
        .rgb => |rgb| @bitCast(@as(u32, 0xff000000) | (@as(u32, rgb.r) << 16) | (@as(u32, rgb.g) << 8) | rgb.b),
    };
}
fn effects(style: Style) i32 {
    const f = style.flags;
    return @as(i32, if (f.bold) 1 else 0) | @as(i32, if (f.italic) 2 else 0) |
        @as(i32, if (f.underline != .none) 4 else 0) | @as(i32, if (f.blink) 8 else 0) |
        @as(i32, if (f.inverse) 16 else 0) | @as(i32, if (f.invisible) 32 else 0) |
        @as(i32, if (f.strikethrough) 64 else 0) | @as(i32, if (f.faint) 256 else 0);
}
fn charset(out: []i32, state: Screen.CharsetState) void {
    out[0] = @intFromBool(state.charsets.g0 == .dec_special);
    out[1] = @intFromBool(state.charsets.g1 == .dec_special);
    out[2] = @intFromBool(state.gl == .G0);
}
fn saved(out: []i32, screen: ?*Screen) void {
    out[2] = 256;
    out[3] = 257;
    out[5] = 24;
    out[8] = 1;
    if (screen) |s| {
        if (s.saved_cursor) |cursor| {
            out[0] = cursor.y;
            out[1] = cursor.x;
            out[2] = color(cursor.style.fg_color, 256);
            out[3] = color(cursor.style.bg_color, 257);
            out[4] = effects(cursor.style);
            out[5] = if (cursor.origin) 28 else 24;
            charset(out[6..9], cursor.charset);
        }
    }
}
pub fn checkpoint(handle: terminal.Terminal, out: [*]i32, len: usize) callconv(lib.calling_conv) c_int {
    if (len < 80) return -1;
    const t = terminal.zigTerminal(handle) orelse return -1;
    @memset(out[0..80], 0);
    @memset(out[38..70], -1);
    out[0] = 1;
    out[1] = t.cols;
    out[2] = t.rows;
    out[3] = flags(t.modes.values);
    out[4] = flags(t.modes.saved);
    out[5] = @intFromBool(t.screens.active_key == .alternate);
    out[6] = @intFromBool(t.modes.get(.insert));
    out[7] = switch (t.screens.active.cursor.cursor_style) {
        .block, .block_hollow => 0,
        .underline => 1,
        .bar => 2,
    };
    out[8] = t.scrolling_region.top;
    out[9] = @as(i32, t.scrolling_region.bottom) + 1;
    out[10] = t.scrolling_region.left;
    out[11] = @as(i32, t.scrolling_region.right) + 1;
    charset(out[12..15], t.screens.active.charset);
    saved(out[16..25], t.screens.get(.primary));
    saved(out[25..34], t.screens.get(.alternate));
    const parser = handle.?.stream.parser;
    out[34] = switch (parser.state) {
        .ground => 0,
        .escape => 1,
        .escape_intermediate => 1,
        .csi_entry, .csi_intermediate, .csi_param, .csi_ignore => 6,
        .osc_string => 10,
        .sos_pm_apc_string => 20,
        .dcs_entry, .dcs_param, .dcs_intermediate, .dcs_passthrough, .dcs_ignore => 13,
    };
    const cursor = t.screens.active.cursor;
    out[71] = effects(cursor.style);
    out[72] = color(cursor.style.fg_color, 256);
    out[73] = color(cursor.style.bg_color, 257);
    out[74] = cursor.x;
    out[75] = cursor.y;
    return 0;
}

const kb_words = 21;

fn writeStack(out: []i32, screen: ?*Screen) void {
    if (screen) |s| {
        out[0] = s.kitty_keyboard.idx;
        for (0..8) |i| out[1 + i] = s.kitty_keyboard.flags[i].int();
    } else {
        out[0] = 0;
        for (0..8) |i| out[1 + i] = 0;
    }
}

pub fn keyboardCheckpoint(handle: terminal.Terminal, out: [*]i32, len: usize) callconv(lib.calling_conv) c_int {
    if (len < kb_words) return -1;
    const t = terminal.zigTerminal(handle) orelse return -1;
    @memset(out[0..kb_words], 0);
    out[0] = 1;
    if (t.flags.modify_other_keys_2) out[1] |= 1;
    if (t.modes.values.alt_esc_prefix) out[1] |= 1 << 1;
    if (t.modes.values.ignore_keypad_with_numlock) out[1] |= 1 << 2;
    if (t.modes.values.backarrow_key_mode) out[1] |= 1 << 3;
    if (t.modes.saved.alt_esc_prefix) out[1] |= 1 << 4;
    if (t.modes.saved.ignore_keypad_with_numlock) out[1] |= 1 << 5;
    if (t.modes.saved.backarrow_key_mode) out[1] |= 1 << 6;
    const primary = t.screens.get(.primary) orelse return -1;
    writeStack(out[2..11], primary);
    if (t.screens.get(.alternate)) |alt| {
        out[1] |= 1 << 7;
        writeStack(out[11..20], alt);
    } else {
        writeStack(out[11..20], null);
    }
    return 0;
}

fn validStack(words: []const i32) bool {
    if (words[0] < 0 or words[0] > 7) return false;
    for (0..8) |i| if (words[1 + i] < 0 or words[1 + i] > 31) return false;
    return true;
}

fn applyStack(screen: *Screen, words: []const i32) void {
    screen.kitty_keyboard.idx = @intCast(words[0]);
    for (0..8) |i| screen.kitty_keyboard.flags[i] = @bitCast(@as(u5, @intCast(words[1 + i])));
}

pub fn keyboardRestore(handle: terminal.Terminal, in: [*]const i32, len: usize) callconv(lib.calling_conv) c_int {
    if (len < kb_words or in[0] != 1) return -1;
    const t = terminal.zigTerminal(handle) orelse return -1;
    const primary = t.screens.get(.primary) orelse return -1;
    const primary_words = in[2..11];
    const alternate_words = in[11..20];
    if (!validStack(primary_words) or !validStack(alternate_words)) return -1;

    var need_alternate = (in[1] & (1 << 7)) != 0;
    for (alternate_words) |word| {
        if (word != 0) need_alternate = true;
    }
    var alternate = t.screens.get(.alternate);
    if (alternate == null and need_alternate) {
        alternate = t.screens.getInit(t.io(), t.gpa(), .alternate, .{
            .cols = t.cols,
            .rows = t.rows,
            .max_scrollback_bytes = 0,
            .kitty_image_storage_limit = primary.kitty_images.total_limit,
            .kitty_image_loading_limits = primary.kitty_images.image_limits,
        }) catch return -1;
    }

    applyStack(primary, primary_words);
    if (alternate) |screen| applyStack(screen, alternate_words);
    t.flags.modify_other_keys_2 = (in[1] & 1) != 0;
    t.modes.values.alt_esc_prefix = (in[1] & (1 << 1)) != 0;
    t.modes.values.ignore_keypad_with_numlock = (in[1] & (1 << 2)) != 0;
    t.modes.values.backarrow_key_mode = (in[1] & (1 << 3)) != 0;
    t.modes.saved.alt_esc_prefix = (in[1] & (1 << 4)) != 0;
    t.modes.saved.ignore_keypad_with_numlock = (in[1] & (1 << 5)) != 0;
    t.modes.saved.backarrow_key_mode = (in[1] & (1 << 6)) != 0;
    return 0;
}

pub fn animationTick(handle: terminal.Terminal, now_ms: u64) callconv(lib.calling_conv) i64 {
    const t = terminal.zigTerminal(handle) orelse return -1;
    return if (t.screens.active.kitty_images.animationTick(t.screens.active.io, now_ms)) |delay|
        @intCast(delay)
    else
        -1;
}

pub fn enableInlineImages(handle: terminal.Terminal) callconv(lib.calling_conv) void {
    const wrapper = handle orelse return;
    wrapper.stream.parser.osc_parser.max_allocating_bytes = 8 * 1024 * 1024 + 1024;
}
pub fn addInlineImage(handle: terminal.Terminal, rgba: [*]const u8, width: u32, height: u32) callconv(lib.calling_conv) c_int {
    const t = terminal.zigTerminal(handle) orelse return -1;
    const screen = t.screens.active;
    const count = @as(u64, width) * height;
    if (width == 0 or height == 0 or count > 4 * 1024 * 1024) return -1;
    const pixels = screen.alloc.dupe(u8, rgba[0 .. @as(usize, @intCast(count)) * 4]) catch return -1;
    const storage = &screen.kitty_images;
    const id = storage.nextImageId(.implicit);
    storage.addImage(screen.io, screen.alloc, screen, .{
        .id = id,
        .width = width,
        .height = height,
        .format = .rgba,
        .data = .{ .complete = pixels },
    }) catch {
        screen.alloc.free(pixels);
        return -1;
    };
    const graphics = @import("../kitty/graphics.zig");
    var buffer: [96]u8 = undefined;
    const text = std.fmt.bufPrint(&buffer, "a=p,i={d},q=2", .{id}) catch return -1;
    var command = graphics.CommandParser.parseString(screen.alloc, text) catch return -1;
    defer command.deinit(screen.alloc);
    _ = graphics.execute(screen.io, screen.alloc, t, &command);
    return 0;
}

pub fn selectionValid(handle: terminal.Terminal) callconv(lib.calling_conv) c_int {
    const t = terminal.zigTerminal(handle) orelse return 0;
    const screen = t.screens.active;
    const selection = screen.selection orelse return 0;
    const bounds = selection.bounds.tracked;
    if (bounds.start.garbage or bounds.end.garbage) {
        screen.clearSelection();
        return 0;
    }
    return 1;
}

pub fn touchCompression(handle: terminal.Terminal) callconv(lib.calling_conv) void {
    const t = terminal.zigTerminal(handle) orelse return;
    if (t.screens.get(.primary)) |primary| {
        const state = &primary.pages.page_compression;
        state.* = .{ .activity_serial = state.activity_serial +% 1 };
    }
}

fn packRgb(opt: anytype, def: i32) i32 {
    return if (opt) |c| (@as(i32, c.r) << 16) | (@as(i32, c.g) << 8) | c.b else def;
}

pub fn colorScheme(handle: terminal.Terminal) callconv(lib.calling_conv) c_int {
    const t = terminal.zigTerminal(handle) orelse return -1;
    const bg = packRgb(t.colors.background.get(), 0x000000);
    const r: f64 = @floatFromInt((bg >> 16) & 0xff);
    const g: f64 = @floatFromInt((bg >> 8) & 0xff);
    const b: f64 = @floatFromInt(bg & 0xff);
    const brightness = @sqrt(r * r * 0.241 + g * g * 0.691 + b * b * 0.068);
    return if (brightness < 130.0) 1 else 0;
}

pub fn stateFlags(handle: terminal.Terminal, dyn_out: ?*[3]i32) callconv(lib.calling_conv) c_int {
    const wrapper = handle orelse return 0;
    const t = wrapper.terminal;
    const screen = t.screens.active;
    var result: c_int = 0;
    if (t.flags.dirty.palette) result |= 1 << 0;
    if (t.screens.active_key == .alternate) result |= 1 << 1;
    const rev = t.modes.get(.reverse_colors);
    if (rev) result |= 1 << 2;
    if (screen.kitty_images.placements.count() > 0) result |= 1 << 3;
    if (screen.pages.viewport == .active) result |= 1 << 4;
    if (!wrapper.stream.ground()) result |= 1 << 5;
    if (dyn_out) |dyn| {
        const fg = packRgb(t.colors.foreground.get(), 0xffffff);
        const bg = packRgb(t.colors.background.get(), 0x000000);
        const eff_fg = if (rev) bg else fg;
        const eff_bg = if (rev) fg else bg;
        dyn[0] = eff_fg;
        dyn[1] = eff_bg;
        dyn[2] = packRgb(t.colors.cursor.get(), eff_fg);
    }
    return result;
}

pub fn readColors(handle: terminal.Terminal, out: [*]i32, len: usize) callconv(lib.calling_conv) c_int {
    if (len < 259) return -1;
    const t = terminal.zigTerminal(handle) orelse return -1;
    for (t.colors.palette.current, 0..) |c, i| {
        out[i] = (@as(i32, c.r) << 16) | (@as(i32, c.g) << 8) | c.b;
    }
    const fg = packRgb(t.colors.foreground.get(), 0xffffff);
    const bg = packRgb(t.colors.background.get(), 0x000000);
    const rev = t.modes.get(.reverse_colors);
    const eff_fg = if (rev) bg else fg;
    const eff_bg = if (rev) fg else bg;
    out[256] = eff_fg;
    out[257] = eff_bg;
    out[258] = packRgb(t.colors.cursor.get(), eff_fg);
    return 259;
}
