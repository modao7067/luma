#!/usr/bin/env python3
COMMAND_DESCRIPTION = """Build the pinned Android ARM64 Ghostty v1.1.0 core and Luma JNI/VTD; no network or App installation."""
from pathlib import Path
import argparse, hashlib, os, shutil, struct, subprocess

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
GHOSTTY_COMMIT = '58deb5fb9250'
VTD_PROTO_VERSION = 4
VTD_PROTO_REV = 13
parser = argparse.ArgumentParser(description=COMMAND_DESCRIPTION)
parser.add_argument('--source', type=Path, required=True, help='Clean Ghostty 58deb5fb9250 (vt-1.1.0) source (with offline Zig dependencies)')
parser.add_argument('--zig', type=Path, required=True, help='Zig 0.17.0 executable')
parser.add_argument('--ndk', type=Path, required=True, help='Android NDK root')
parser.add_argument('--build-dir', type=Path, default=HERE / 'build')
parser.add_argument('--local-cache', type=Path)
parser.add_argument('--global-cache', type=Path)
args = parser.parse_args()
ORIGINAL = args.source.resolve()
BUILD = args.build_dir.resolve()
SRC = BUILD / f'ghostty-source-{GHOSTTY_COMMIT}'
SRC_STAMP = BUILD / f'.ghostty-source-{GHOSTTY_COMMIT}.stamp'
zig = args.zig.resolve()
ndk = args.ndk.resolve()
version = subprocess.check_output([str(zig), 'version'], text=True).strip()
if version != '0.17.0':
    parser.error('This adapter requires Zig 0.17.0, got ' + version)
if not (ORIGINAL / 'src/lib_vt.zig').is_file():
    parser.error('Missing Ghostty source')


def source_fingerprint(root):
    h = hashlib.sha256()
    h.update(f'{GHOSTTY_COMMIT}\0{root}\0'.encode())
    for rel in ('build.zig', 'build.zig.zon', 'src/lib_vt.zig', 'src/terminal/c/main.zig'):
        candidate = root / rel
        if candidate.is_file():
            h.update(rel.encode() + b'\0' + candidate.read_bytes() + b'\0')
    return h.hexdigest()


abi_hash = hashlib.sha256(f'{GHOSTTY_COMMIT}:v{VTD_PROTO_VERSION}.{VTD_PROTO_REV}:vt-1.1.0'.encode()).hexdigest()[:8]
ABI_ID = f'{GHOSTTY_COMMIT}-{abi_hash}'
BUILD.mkdir(parents=True, exist_ok=True)
expected_stamp = source_fingerprint(ORIGINAL)
if not SRC.is_dir() or not SRC_STAMP.is_file() or SRC_STAMP.read_text().strip() != expected_stamp:
    tmp_src = BUILD / f'.ghostty-source-{GHOSTTY_COMMIT}.{os.getpid()}.tmp'
    if tmp_src.exists():
        shutil.rmtree(tmp_src)
    shutil.copytree(ORIGINAL, tmp_src, ignore=shutil.ignore_patterns('.zig-cache', 'zig-out', '.git', 'result', 'result-*'))
    if SRC.exists():
        shutil.rmtree(SRC)
    os.replace(tmp_src, SRC)
    SRC_STAMP.write_text(expected_stamp + '\n')
shutil.copy2(HERE / 'zig/luma.zig', SRC / 'src/terminal/c/luma.zig')
exports = {
    'restoreMedia': 'luma_ghostty_restore_media',
    'checkpoint': 'luma_ghostty_checkpoint',
    'keyboardCheckpoint': 'luma_ghostty_keyboard_checkpoint',
    'keyboardRestore': 'luma_ghostty_keyboard_restore',
    'animationTick': 'luma_ghostty_animation_tick',
    'enableInlineImages': 'luma_ghostty_inline_enable',
    'addInlineImage': 'luma_ghostty_inline_add',
    'selectionValid': 'luma_ghostty_selection_valid',
    'touchCompression': 'luma_ghostty_compression_touch',
    'stateFlags': 'luma_ghostty_state_flags',
    'readColors': 'luma_ghostty_read_colors',
    'colorScheme': 'luma_ghostty_color_scheme',
    'imageLayout': 'luma_ghostty_image_layout',
    'dotLock': 'luma_ghostty_dot_lock',
    'dotUnlock': 'luma_ghostty_dot_unlock',
}
f = SRC / 'src/terminal/c/main.zig'
s = (ORIGINAL / 'src/terminal/c/main.zig').read_text()
for name, symbol in exports.items():
    s += '\npub const ' + symbol + ' = @import("luma.zig").' + name + ';\n'
f.write_text(s)
f = SRC / 'src/lib_vt.zig'
s = (ORIGINAL / 'src/lib_vt.zig').read_text()
for name, symbol in exports.items():
    line = '        @export(&c.' + symbol + ', .{ .name = "' + symbol + '" });'
    s = s.replace('        const c = terminal.c_api;', '        const c = terminal.c_api;\n' + line)
f.write_text(s)
f = SRC / 'src/terminal/osc.zig'
s = (ORIGINAL / 'src/terminal/osc.zig').read_text()
old = '            .@"1337",\n            => switch (c) {\n                \';\' => self.captureTrailing(.fixed),'
assert old in s
s = s.replace(old, old.replace('.fixed', '.allocating'))
f.write_text(s)
f = SRC / 'src/terminal/osc/parsers/iterm2.zig'
s = (ORIGINAL / 'src/terminal/osc/parsers/iterm2.zig').read_text()
s = s.replace('pub fn parse(parser: *Parser, _: ?u8)', 'pub fn parse(parser: *Parser, terminator_ch: ?u8)')
anchor = '    cap.writer.writeByte(0) catch {'
inline = '    const raw = cap.trailing();\n    if (std.mem.startsWith(u8, raw, "File=") or std.mem.startsWith(u8, raw, "MultipartFile=") or\n        std.mem.startsWith(u8, raw, "FilePart=") or std.mem.eql(u8, raw, "FileEnd")) {\n        const count = raw.len;\n        cap.writeSlice("     ") catch return null;\n        const all = cap.trailing();\n        std.mem.copyBackwards(u8, all[5..], all[0..count]);\n        @memcpy(all[0..5], "1337;");\n        parser.command = .{ .unknown = .{ .content = all, .truncated = false,\n            .terminator = @import("../../osc.zig").Terminator.init(terminator_ch) } };\n        return &parser.command;\n    }\n'
assert anchor in s
s = s.replace(anchor, inline + anchor)
f.write_text(s)
f = SRC / 'src/terminal/kitty/graphics_image.zig'
s = (ORIGINAL / 'src/terminal/kitty/graphics_image.zig').read_text()
start = s.index('        var file = std.Io.Dir.cwd().openFile(', s.index('    fn readFile('))
end = s.index('        // We\'ll populate a delete path', start)
s = s[:start] + '''        const fd = luma_open_frame_file(path.ptr, path.len);
        if (fd < 0) return error.InvalidData;
        var file: std.Io.File = .{ .handle = fd, .flags = .{ .nonblocking = false } };

''' + s[end:]
s = 'extern fn luma_open_frame_file(path: [*]const u8, len: usize) c_int;\n' + s
if (ORIGINAL / 'src/terminal/apc.zig').is_file():
    s = s.replace('    metadata: packed struct(u32) {', '    luma_slot: u32 = 0,\n    luma_rank: u4 = 0,\n    luma_bg_scale: u8 = 0,\n    luma_dot_radius: u8 = 0,\n    luma_hdr_peak: u8 = 0,\n    luma_effects: u8 = 0,\n    luma_registered: bool = false,\n    luma_prev_registered: bool = false,\n    luma_prev_gen: u64 = 0,\n    luma_prev_data: []u8 = &.{},\n    metadata: packed struct(u32) {', 1)
    old_meta = '        placement_count: u30 = 0,'
    assert old_meta in s
    s = s.replace(old_meta, '        luma_layout: u2 = 0,\n        placement_count: u28 = 0,', 1)
    old_deinit = '    pub fn deinit(self: *Image, alloc: Allocator) void {\n        self.data.deinit(alloc);'
    assert old_deinit in s
    s = s.replace(old_deinit, '    pub fn deinit(self: *Image, alloc: Allocator) void {\n        if (self.luma_registered or self.luma_prev_registered or self.luma_prev_data.len > 0) {\n            @import("../c/luma.zig").deinitLumaImage(self, alloc);\n        }\n        self.data.deinit(alloc);', 1)
f.write_text(s)


def patch_required(rel_path, replacements):
    src_text = (ORIGINAL / rel_path).read_text()
    for target, replacement in replacements:
        assert target in src_text, f'missing anchor in {rel_path}: {target[:80]!r}'
        src_text = src_text.replace(target, replacement, 1)
    (SRC / rel_path).write_text(src_text)


if (ORIGINAL / 'src/terminal/apc.zig').is_file():
    patch_required('src/terminal/apc.zig', [
        (
            'const kitty_gfx = @import("kitty/graphics.zig");',
            'const kitty_gfx = @import("kitty/graphics.zig");\nconst luma_apc = @import("c/luma.zig");',
        ),
        (
            '    max_bytes: std.EnumMap(Protocol, usize) = .initFullWith(.{\n        .kitty = Protocol.defaultMaxBytes(.kitty),\n        .glyph = Protocol.defaultMaxBytes(.glyph),\n    }),',
            '    max_bytes: std.EnumMap(Protocol, usize) = .initFullWith(.{\n        .kitty = Protocol.defaultMaxBytes(.kitty),\n        .glyph = Protocol.defaultMaxBytes(.glyph),\n        .luma = Protocol.defaultMaxBytes(.luma),\n    }),',
        ),
        (
            '    enabled: std.EnumSet(Protocol) = .full,\n\n    pub fn deinit(self: *Handler) void {\n        self.state.deinit();\n    }',
            '    enabled: std.EnumSet(Protocol) = .full,\n    luma_apc_cache: std.ArrayList(u8) = .empty,\n    luma_apc_alloc: ?Allocator = null,\n\n    pub fn deinit(self: *Handler) void {\n        self.state.deinit();\n        if (self.luma_apc_alloc) |a| {\n            self.luma_apc_cache.deinit(a);\n            self.luma_apc_cache = .empty;\n            self.luma_apc_alloc = null;\n        }\n    }',
        ),
        (
            '                    break :id;\n                }\n\n                // If we hit `;` then identify...',
            '                    break :id;\n                }\n\n                if (id.len == 0 and byte == \'L\') {\n                    if (comptime build_options.kitty_graphics) {\n                        if (self.enabled.contains(.luma)) {\n                            var cache = self.luma_apc_cache;\n                            if (self.luma_apc_alloc) |prev_alloc| {\n                                if (prev_alloc.ptr != alloc.ptr or prev_alloc.vtable != alloc.vtable) {\n                                    cache.deinit(prev_alloc);\n                                    cache = .empty;\n                                }\n                            }\n                            self.luma_apc_cache = .empty;\n                            self.luma_apc_alloc = null;\n                            cache.items.len = 0;\n                            self.state = .{ .luma = .initWithBuf(\n                                alloc,\n                                cache,\n                                self.max_bytes.get(.luma) orelse\n                                    Protocol.defaultMaxBytes(.luma),\n                            ) };\n                        } else {\n                            self.state = .ignore;\n                        }\n                    } else {\n                        self.state = .ignore;\n                    }\n                    break :id;\n                }\n\n                // If we hit `;` then identify...',
        ),
        (
            '            .glyph => |*p| if (comptime build_options.glyph_protocol) {\n                p.feed(byte) catch |err| {\n                    log.warn("glyph protocol error: {}", .{err});\n                    p.deinit();\n                    self.state = .ignore;\n                };\n            } else unreachable,\n        }',
            '            .glyph => |*p| if (comptime build_options.glyph_protocol) {\n                p.feed(byte) catch |err| {\n                    log.warn("glyph protocol error: {}", .{err});\n                    p.deinit();\n                    self.state = .ignore;\n                };\n            } else unreachable,\n\n            .luma => |*p| if (comptime build_options.kitty_graphics) {\n                p.feed(byte);\n            } else unreachable,\n        }',
        ),
        (
            '                .glyph => |*p| if (comptime build_options.glyph_protocol) {\n                    p.feedSlice(rem) catch |err| {\n                        log.warn("glyph protocol error: {}", .{err});\n                        p.deinit();\n                        self.state = .ignore;\n                    };\n                    return;\n                } else unreachable,\n            }',
            '                .glyph => |*p| if (comptime build_options.glyph_protocol) {\n                    p.feedSlice(rem) catch |err| {\n                        log.warn("glyph protocol error: {}", .{err});\n                        p.deinit();\n                        self.state = .ignore;\n                    };\n                    return;\n                } else unreachable,\n\n                .luma => |*p| if (comptime build_options.kitty_graphics) {\n                    p.feedSlice(rem);\n                    return;\n                } else unreachable,\n            }',
        ),
        (
            '                break :glyph_cmd .{ .glyph = command };\n            },\n        };',
            '                break :glyph_cmd .{ .glyph = command };\n            },\n\n            .luma => |*p| luma_cmd: {\n                if (comptime !build_options.kitty_graphics) unreachable;\n                break :luma_cmd .{ .luma = p.complete(&self.luma_apc_cache, &self.luma_apc_alloc) };\n            },\n        };',
        ),
        (
            '    /// Glyph protocol\n    glyph: if (build_options.glyph_protocol)\n        glyph.CommandParser\n    else\n        void,',
            '    /// Glyph protocol\n    glyph: if (build_options.glyph_protocol)\n        glyph.CommandParser\n    else\n        void,\n\n    luma: if (build_options.kitty_graphics)\n        luma_apc.LumaApcParser\n    else\n        void,',
        ),
        (
            '            .kitty => |*v| if (comptime build_options.kitty_graphics)\n                v.deinit()\n            else\n                unreachable,\n        }',
            '            .kitty => |*v| if (comptime build_options.kitty_graphics)\n                v.deinit()\n            else\n                unreachable,\n            .luma => |*v| if (comptime build_options.kitty_graphics)\n                v.deinit()\n            else\n                unreachable,\n        }',
        ),
        (
            'pub const Protocol = enum {\n    kitty,\n    glyph,',
            'pub const Protocol = enum {\n    kitty,\n    glyph,\n    luma,',
        ),
        (
            '            .glyph => 1 * 1024 * 1024,\n        };',
            '            .glyph => 1 * 1024 * 1024,\n            .luma => luma_apc.luma_default_apc_max_bytes,\n        };',
        ),
        (
            '    glyph: if (build_options.glyph_protocol)\n        glyph.Request\n    else\n        void,\n\n    unknown: Unknown,',
            '    glyph: if (build_options.glyph_protocol)\n        glyph.Request\n    else\n        void,\n\n    luma: if (build_options.kitty_graphics)\n        luma_apc.LumaApcPayload\n    else\n        void,\n\n    unknown: Unknown,',
        ),
        (
            '            .unknown => |*v| v.deinit(alloc),\n        }',
            '            .luma => |*v| if (comptime build_options.kitty_graphics)\n                v.deinit(alloc)\n            else\n                unreachable,\n\n            .unknown => |*v| v.deinit(alloc),\n        }',
        ),
    ])
    patch_required('src/terminal/stream_terminal.zig', [
        (
            '            .soft_reset => self.terminal.softReset(),',
            '            .soft_reset => {\n                self.terminal.softReset();\n                self.terminal.luma_media.raw_touch = false;\n                self.terminal.luma_media.scale_cols = 0;\n                self.terminal.luma_media.scale_delta = 0;\n                if (self.effects.write_pty != null) {\n                    self.writePty("v=1,a=m,r=0");\n                    self.writePty("v=1,a=s,r=0");\n                }\n            },',
        ),
        (
            '            .alt_screen_legacy => try self.terminal.switchScreenMode(.@"47", enabled),\n            .alt_screen => try self.terminal.switchScreenMode(.@"1047", enabled),\n            .alt_screen_save_cursor_clear_enter => try self.terminal.switchScreenMode(.@"1049", enabled),',
            '            .alt_screen_legacy, .alt_screen, .alt_screen_save_cursor_clear_enter => {\n                const was_alt = self.terminal.screens.active_key == .alternate;\n                try self.terminal.switchScreenMode(switch (mode) {\n                    .alt_screen_legacy => .@"47",\n                    .alt_screen => .@"1047",\n                    .alt_screen_save_cursor_clear_enter => .@"1049",\n                    else => unreachable,\n                }, enabled);\n                if (was_alt and self.terminal.screens.active_key == .primary) {\n                    self.terminal.luma_media.raw_touch = false;\n                    self.terminal.luma_media.scale_cols = 0;\n                    self.terminal.luma_media.scale_delta = 0;\n                    if (self.effects.write_pty != null) {\n                        self.writePty("v=1,a=m,r=0");\n                        self.writePty("v=1,a=s,r=0");\n                    }\n                }\n            },',
        ),
        (
            '        if (!terminated) return;',
            '        if (!terminated) {\n            if (comptime build_options.kitty_graphics) {\n                if (result == .luma) @import("c/luma.zig").cancelActive(alloc, self.terminal);\n            }\n            return;\n        }',
        ),
        (
            '                    if (final.len > 3) self.writePty(final[0 .. final.len - 1 :0]);\n                }\n            },',
            '                    if (final.len > 3) self.writePty(final[0 .. final.len - 1 :0]);\n                }\n            },\n\n            .luma => |*luma_payload| if (comptime build_options.kitty_graphics) {\n                if (@import("c/luma.zig").executeApc(io, alloc, self.terminal, luma_payload)) |reply| {\n                    if (self.effects.write_pty != null) self.writePty(reply);\n                }\n            },',
        ),
    ])
    patch_required('src/terminal/kitty/graphics_storage.zig', [
        (
            '        img.metadata.placement_count -= 1;',
            '        img.metadata.placement_count -= 1;\n        if (img.metadata.placement_count == 0) {\n            img.luma_slot = 0;\n            img.luma_rank = 0;\n        }',
        ),
        (
            '    loading: ?*LoadingImage = null,',
            '    loading: ?*LoadingImage = null,\n    luma_loading: ?@import("../c/luma.zig").LumaLoading = null,\n    luma_load_buf: std.ArrayList(u8) = .empty,\n    luma_ink_buf: std.ArrayList(u8) = .empty,\n    luma_direct_buf: []u8 = &.{},\n    luma_zlib_buf: []align(16) u8 = &.{},\n    luma_held: std.ArrayList(@import("../c/luma.zig").LumaHeldBuf) = .empty,\n    luma_slots: [8]@import("../c/luma.zig").LumaSlot = .{ .{}, .{}, .{}, .{}, .{}, .{}, .{}, .{} },\n    luma_slot_restore: bool = true,',
        ),
        (
            '    total_limit: usize = 320 * 1000 * 1000, // 320MB',
            '    total_limit: usize = 48 * 1024 * 1024,',
        ),
        (
            '        if (self.loading) |loading| loading.destroy(alloc);',
            '        if (self.loading) |loading| loading.destroy(alloc);\n        @import("../c/luma.zig").deinitLumaStorage(self, alloc);',
        ),
        (
            '        self.total_bytes += rgba.len;\n        img.data.deinit(alloc);',
            '        self.total_bytes += rgba.len;\n        if (img.luma_registered) @import("../c/luma.zig").unregisterCurrentLumaImage(img);\n        img.data.deinit(alloc);',
        ),
        (
            '            self.releaseAnimationBytes(img.data.len());\n            img.data.deinit(alloc);',
            '            self.releaseAnimationBytes(img.data.len());\n            if (img.luma_registered) @import("../c/luma.zig").unregisterCurrentLumaImage(img);\n            img.data.deinit(alloc);',
        ),
    ])
    patch_required('pkg/wuffs/src/zlib.zig', [
        (
            'pub fn decode(',
            'pub fn decoderSize() usize {\n    return c.sizeof__wuffs_zlib__decoder();\n}\n\npub fn decodeExactInto(\n    decoder_buf: []align(16) u8,\n    data: []const u8,\n    dest: []u8,\n) Error!void {\n    if (dest.len == 0) return error.Overflow;\n    const decoder: ?*c.wuffs_zlib__decoder = @ptrCast(decoder_buf.ptr);\n    {\n        const status = c.wuffs_zlib__decoder__initialize(\n            decoder,\n            decoder_buf.len,\n            c.WUFFS_VERSION,\n            c.WUFFS_INITIALIZE__LEAVE_INTERNAL_BUFFERS_UNINITIALIZED,\n        );\n        try check(log, &status);\n    }\n    var source: c.wuffs_base__io_buffer = .{\n        .data = .{ .ptr = @ptrCast(@constCast(data.ptr)), .len = data.len },\n        .meta = .{ .wi = data.len, .ri = 0, .pos = 0, .closed = true },\n    };\n    var output: c.wuffs_base__io_buffer = .{\n        .data = .{ .ptr = @ptrCast(dest.ptr), .len = dest.len },\n        .meta = .{ .wi = 0, .ri = 0, .pos = 0, .closed = false },\n    };\n    const status = c.wuffs_zlib__decoder__transform_io(\n        decoder,\n        &output,\n        &source,\n        c.wuffs_base__empty_slice_u8(),\n    );\n    if (!c.wuffs_base__status__is_ok(&status)) {\n        try check(log, &status);\n        return error.WuffsError;\n    }\n    if (source.meta.ri != data.len or output.meta.wi != dest.len) {\n        return error.WuffsError;\n    }\n}\n\npub fn decode(',
        ),
    ])
    patch_required('src/terminal/Screen.zig', [
        (
            '        .lib => 10 * 1000 * 1000, // 10MB',
            '        .lib => 48 * 1024 * 1024,',
        ),
    ])
    patch_required('src/terminal/Terminal.zig', [
        ('rows: size.CellCountInt,', 'luma_media: @import("c/luma.zig").MediaState = .{},\nrows: size.CellCountInt,'),
        ('pub fn fullReset(self: *Terminal) void {', 'pub fn fullReset(self: *Terminal) void {\n    self.luma_media = .{};'),
        (
            '        .lib => 10 * 1000 * 1000, // 10MB',
            '        .lib => 48 * 1024 * 1024,',
        ),
    ])
    patch_required('src/terminal/formatter.zig', [
        (
            '        for (self.page.lookupGrapheme(cell).?) |gcp| {\n',
            '        for (self.page.lookupGrapheme(cell).?) |gcp| {\n            if (isBrailleInk(cell.codepoint(), gcp)) continue;\n',
        ),
        (
            '            for (self.page.lookupGrapheme(cell).?) |cp| {\n',
            '            for (self.page.lookupGrapheme(cell).?) |cp| {\n                if (isBrailleInk(cell.codepoint(), cp)) continue;\n',
        ),
        (
            'const std = @import("std");\n',
            'const std = @import("std");\nconst isBrailleInk = @import("c/luma.zig").isBrailleInk;\n',
        ),
    ])
    patch_required('src/terminal/snapshot/terminal.zig', [
        ('    try destination.finish();', '    try terminal.luma_media.save(payload);\n    try destination.finish();'),
        ('    var payload: DecodedPayload = payload: {', '    var media: @import("../c/luma.zig").MediaState = .{};\n    var payload: DecodedPayload = payload: {'),
        ('        try record_reader.finish();', '        media = try @import("../c/luma.zig").MediaState.load(record_reader.payloadReader());\n        try record_reader.finish();'),
        ('    errdefer result.deinit(alloc);', '    errdefer result.deinit(alloc);\n    result.luma_media = media;'),
    ])
    patch_required('src/terminal/snapshot/kitty.zig', [
        ('storage.images.count() == 0 and storage.loading == null', 'storage.images.count() == 0 and storage.loading == null and storage.luma_loading == null'),
        ('        try writer.writeByte(@intFromBool(storage.loading != null));', '        try writer.writeByte(@as(u8, @intFromBool(storage.loading != null)) | (@as(u8, @intFromBool(storage.luma_loading != null)) << 1));'),
        ('        if (storage.loading) |loading| try encodeLoading(writer, loading);', '        if (storage.loading) |loading| try encodeLoading(writer, loading);\n        try @import("../c/luma.zig").saveLoading(writer, storage);'),
        ('    if (loading_present != 0) try decodeLoading(', '    if (loading_present & 1 != 0) try decodeLoading('),
        ('    try record_reader.finish();\n\n    storage.next_image_id', '    if (loading_present & 2 != 0) try @import("../c/luma.zig").loadLoading(reader, alloc, storage, record_reader.header.payload_len);\n    try record_reader.finish();\n\n    storage.next_image_id'),
        (
            '    try io.writeInt(writer, u32, img.number);',
            '    try io.writeInt(writer, u32, if (img.metadata.luma_layout == 0) img.number else img.luma_slot);',
        ),
        (
            '    try io.writeInt(writer, u64, img.data.len());',
            '    try io.writeInt(writer, u64, img.data.len());\n    if (img.metadata.luma_layout != 0) {\n        try writer.writeByte(img.luma_bg_scale);\n        try writer.writeByte(img.luma_dot_radius);\n        try writer.writeByte(img.luma_hdr_peak);\n        try writer.writeByte(img.luma_effects);\n    }',
        ),
        (
            '        const data_len = try io.readInt(reader, u64);',
            '        const data_len = try io.readInt(reader, u64);\n        const luma_bg_scale: u8 = if (flags.luma_layout != 0) try reader.takeByte() else 0;\n        const luma_dot_radius: u8 = if (flags.luma_layout != 0) try reader.takeByte() else 0;\n        const luma_hdr_peak: u8 = if (flags.luma_layout != 0) try reader.takeByte() else 0;\n        const luma_effects: u8 = if (flags.luma_layout != 0) try reader.takeByte() else 0;',
        ),
        (
            '                .number = number,',
            '                .number = if (flags.luma_layout == 0) number else 0,\n                .luma_slot = if (flags.luma_layout != 0 and flags.luma_rank > 0 and flags.luma_rank <= 8) number else 0,\n                .luma_rank = if (flags.luma_layout != 0) flags.luma_rank else 0,\n                .luma_bg_scale = luma_bg_scale,\n                .luma_dot_radius = luma_dot_radius,\n                .luma_hdr_peak = luma_hdr_peak,\n                .luma_effects = luma_effects,',
        ),
        (
            'const ImageFlags = packed struct(u8) {\n    transient: bool = false,\n    implicit_id: bool = false,\n    _padding: u6 = 0,\n};',
            'const ImageFlags = packed struct(u8) {\n    transient: bool = false,\n    implicit_id: bool = false,\n    luma_layout: u2 = 0,\n    luma_rank: u4 = 0,\n};',
        ),
        (
            'fn imageFlags(img: *const Image) ImageFlags {\n    return .{\n        .transient = img.metadata.transient,\n        .implicit_id = img.metadata.implicit_id,\n    };\n}',
            'fn imageFlags(img: *const Image) ImageFlags {\n    return .{\n        .transient = img.metadata.transient,\n        .implicit_id = img.metadata.implicit_id,\n        .luma_layout = img.metadata.luma_layout,\n        .luma_rank = img.luma_rank,\n    };\n}',
        ),
        (
            '        var valid = valid: {\n            if (id == 0) break :valid false;\n            const f = format orelse break :valid false;\n            const expected = imageLen(width, height, f) orelse\n                break :valid false;\n            break :valid expected == data_len;\n        };',
            '        var valid = valid: {\n            if (id == 0) break :valid false;\n            const f = format orelse break :valid false;\n            const expected = imageLen(width, height, f) orelse\n                break :valid false;\n            if (expected != data_len) break :valid false;\n            break :valid switch (flags.luma_layout) {\n                0 => true,\n                1 => f == .rgb and width >= 2 and height >= 4 and (width & 1) == 0 and (height & 3) == 0 and luma_bg_scale <= 64 and (luma_dot_radius == 0 or (luma_dot_radius >= 20 and luma_dot_radius <= 50)) and (luma_hdr_peak == 0 or (luma_hdr_peak >= 12 and luma_hdr_peak <= 80)) and luma_effects <= 15,\n                2 => f == .rgba and width >= 1 and height >= 2 and (height & 1) == 0 and luma_bg_scale <= 64 and (luma_dot_radius == 0 or (luma_dot_radius >= 20 and luma_dot_radius <= 50)) and (luma_hdr_peak == 0 or (luma_hdr_peak >= 12 and luma_hdr_peak <= 80)) and luma_effects <= 15,\n                else => false,\n            };\n        };',
        ),
        (
            '                .metadata = .{\n                    .transient = flags.transient,\n                    .implicit_id = flags.implicit_id,\n                },',
            '                .metadata = .{\n                    .transient = flags.transient,\n                    .implicit_id = flags.implicit_id,\n                    .luma_layout = flags.luma_layout,\n                },',
        ),
        (
            '            .metadata = .{\n                .transient = flags.transient,\n                .implicit_id = flags.implicit_id,\n            },',
            '            .metadata = .{\n                .transient = flags.transient,\n                .implicit_id = flags.implicit_id,\n                .luma_layout = flags.luma_layout,\n            },',
        ),
        (
            '    const storage = &target.?.screen.kitty_images;\n    const attached = switch (frame) {',
            '    const storage = &target.?.screen.kitty_images;\n    if (frame == 1) {\n        if (storage.images.getPtr(image_id)) |img| {\n            if (img.metadata.luma_layout == 2) {\n                if ((data.len & 3) != 0) return result;\n                var idx: usize = 0;\n                while (idx < data.len) : (idx += 4) {\n                    if (data[idx] > 7) return result;\n                }\n            }\n        }\n    }\n    const attached = switch (frame) {',
        ),
    ])


def needs_baseline_maker():
    if os.uname().machine != 'aarch64':
        return False
    cpuinfo = Path('/proc/cpuinfo')
    if not cpuinfo.is_file():
        return False
    for row in cpuinfo.read_text(errors='ignore').splitlines():
        if row.startswith('Features'):
            return 'mops' not in row.split()
    return False


def ensure_baseline_maker(env_map):
    host_dir = BUILD / f'zig-host-baseline-{version}'
    fixed_lib = host_dir / 'lib'
    maker_bin = host_dir / 'maker'
    if not fixed_lib.is_dir():
        host_dir.mkdir(parents=True, exist_ok=True)
        shutil.copytree(zig.parent / 'lib', fixed_lib)
        arm_file = fixed_lib / 'std/zig/system/arm.zig'
        arm_src = arm_file.read_text()
        arm_anchor = '        cpu.features.populateDependencies(cpu.arch.allFeaturesList());\n'
        assert arm_anchor in arm_src
        arm_file.write_text(arm_src.replace(
            arm_anchor,
            arm_anchor + '        cpu.features.removeFeature(@intFromEnum(Target.aarch64.Feature.mops));\n',
            1,
        ))
        maker_file = fixed_lib / 'compiler/Maker.zig'
        maker_src = maker_file.read_text()
        maker_anchor = '        "-fsingle-threaded", //\n'
        assert maker_anchor in maker_src
        maker_file.write_text(maker_src.replace(
            maker_anchor,
            maker_anchor + '        "-mcpu", "baseline", //\n',
            1,
        ))
        compile_file = fixed_lib / 'compiler/Maker/Step/Compile.zig'
        compile_src = compile_file.read_text()
        compile_anchor = '                    zig_args.appendAssumeCapacity("--no-dynamic-linker");\n                }\n            }\n        }\n'
        assert compile_anchor in compile_src
        compile_file.write_text(compile_src.replace(
            compile_anchor,
            '                    zig_args.appendAssumeCapacity("--no-dynamic-linker");\n                }\n            }\n        } else {\n            try zig_args.appendSlice(gpa, &.{ "-mcpu", "baseline" });\n        }\n',
            1,
        ))
    if not maker_bin.is_file():
        subprocess.run([
            str(zig), 'build-exe', '-O', 'ReleaseFast', '-mcpu=baseline',
            '--zig-lib-dir', str(fixed_lib),
            str(fixed_lib / 'compiler/Maker.zig'),
            '-femit-bin=' + str(maker_bin),
        ], env=env_map, check=True)
    return maker_bin, fixed_lib


env = os.environ.copy()
env['ANDROID_NDK_HOME'] = str(ndk)
for key, value in [('ZIG_LOCAL_CACHE_DIR', args.local_cache), ('ZIG_GLOBAL_CACHE_DIR', args.global_cache)]:
    if value:
        env[key] = str(value.resolve())
global_cache = Path(env.get('ZIG_GLOBAL_CACHE_DIR') or (Path.home() / '.cache/zig')).resolve()
use_baseline_maker = needs_baseline_maker()
maker_pair = ensure_baseline_maker(env) if use_baseline_maker else None


def run_zig_build(target_triple, prefix_dir):
    version_args = ['-Dversion-string=1.4.1-dev', '-Dlib-version-string=1.1.0-dev']
    if maker_pair is not None:
        maker_bin, fixed_lib = maker_pair
        cmd = [
            str(maker_bin), 'build',
            '--zig-lib=' + str(fixed_lib),
            '--zig=' + str(zig),
            '--global-cache=' + str(global_cache),
            '--seed=0',
            *version_args,
            '-Demit-lib-vt',
            '-Doptimize=ReleaseFast',
            '-Dtarget=' + target_triple,
            '-Dcpu=baseline',
            '--prefix', str(prefix_dir),
        ]
    else:
        cmd = [
            str(zig), 'build',
            *version_args,
            '-Demit-lib-vt',
            '-Doptimize=ReleaseFast',
            '-Dtarget=' + target_triple,
            '-Dcpu=baseline',
            '--prefix', str(prefix_dir),
        ]
    subprocess.run(cmd, cwd=SRC, env=env, check=True)


android_prefix = BUILD / f'ghostty-{GHOSTTY_COMMIT}'
run_zig_build('aarch64-linux-android', android_prefix)
sysroots = list((ndk / 'toolchains/llvm/prebuilt').glob('*/sysroot'))
if len(sysroots) != 1:
    parser.error('Expected one NDK sysroot')
sysroot = sysroots[0]
crt = sysroot / 'usr/lib/aarch64-linux-android/29'
libc = BUILD / 'libc-android-29.txt'
libc.write_text(
    'include_dir=' + str(sysroot / 'usr/include')
    + '\nsys_include_dir=' + str(sysroot / 'usr/include/aarch64-linux-android')
    + '\ncc_dir=' + str(crt)
    + '\ncrt_dir=' + str(crt)
    + '\nmsvc_lib_dir=\nkernel32_lib_dir=\ndarwin_sdk_dir=\n'
)
out = BUILD / 'out/libluma_vt_jni.so'
out.parent.mkdir(exist_ok=True)
subprocess.run([
    str(zig), 'build-lib', '-dynamic', '-lc', '-ljnigraphics',
    '-O', 'ReleaseSafe', '-target', 'aarch64-linux-android', '-mcpu=baseline',
    '--name', 'luma_vt_jni',
    '-fsoname=libluma_vt_jni.so', '-fstrip',
    '-z', 'max-page-size=16384',
    '--libc', str(libc),
    f'-DLUMA_VTD_ABI_ID="{ABI_ID}"',
    '-I', str(android_prefix / 'include'),
    '-I', str(sysroot / 'usr/include'),
    '-L', str(crt),
    '-femit-bin=' + str(out),
    *[flag for source in sorted((HERE / 'jni').glob('*.c')) for flag in (
        '-cflags', *(['-O3', '-fno-sanitize=undefined'] if source.name == 'luma_dots_jni.c' else ['-O2', '-fno-sanitize=undefined']), '--', str(source))],
    str(android_prefix / 'lib/libghostty-vt.a'),
], env=env, check=True)
package = HERE / 'jniLibs/arm64-v8a/libluma_vt_jni.so'
package.parent.mkdir(parents=True, exist_ok=True)
tmp_jni = package.with_suffix('.so.tmp')
shutil.copy2(out, tmp_jni)
os.replace(tmp_jni, package)
print('Built and staged', package)

vtd_src = REPO / 'backend/root/luma_vtd.c'
if vtd_src.is_file():
    vtd_prefix = BUILD / f'ghostty-musl-{GHOSTTY_COMMIT}'
    run_zig_build('aarch64-linux-musl', vtd_prefix)
    vtd_out = BUILD / 'out/libluma_vtd.so'
    subprocess.run([
        str(zig), 'cc', '-target', 'aarch64-linux-musl', '-mcpu=baseline', '-O2', '-fPIE',
        '-Wall', '-Wextra', '-Werror',
        '-Wl,-z,max-page-size=16384', '-Wl,-z,noexecstack', '-Wl,--gc-sections', '-Wl,-s',
        f'-DLUMA_VTD_ABI_ID="{ABI_ID}"',
        '-I', str(vtd_prefix / 'include'),
        str(vtd_src),
        str(vtd_prefix / 'lib/libghostty-vt.a'),
        '-o', str(vtd_out),
    ], env=env, check=True)
    data = vtd_out.read_bytes()
    if len(data) < 0x40 or data[:4] != b'\x7fELF' or data[4] != 2 or data[5] != 1 or struct.unpack_from('<HH', data, 16) != (3, 183):
        raise SystemExit('libluma_vtd.so must be AArch64 ELF64 PIE')
    phoff = struct.unpack_from('<Q', data, 32)[0]
    phentsize, phnum = struct.unpack_from('<HH', data, 54)
    loads = 0
    for i in range(phnum):
        p_type, p_flags, _off, _va, _pa, _fs, _ms, p_align = struct.unpack_from('<IIQQQQQQ', data, phoff + i * phentsize)
        if p_type == 3:
            raise SystemExit('libluma_vtd.so must be statically linked')
        if p_type == 1:
            loads += 1
            if p_align < 0x4000:
                raise SystemExit('libluma_vtd.so PT_LOAD align < 16KB')
        if p_type == 0x6474E551 and (p_flags & 1):
            raise SystemExit('libluma_vtd.so GNU_STACK executable')
    if loads == 0:
        raise SystemExit('libluma_vtd.so has no PT_LOAD')
    vtd_pkg = REPO / 'runtime/root/src/main/jniLibs/arm64-v8a/libluma_vtd.so'
    vtd_pkg.parent.mkdir(parents=True, exist_ok=True)
    tmp_vtd = vtd_pkg.with_suffix('.so.tmp')
    shutil.copy2(vtd_out, tmp_vtd)
    os.chmod(tmp_vtd, 0o755)
    os.replace(tmp_vtd, vtd_pkg)
    print('Built and staged', vtd_pkg, 'abi', ABI_ID)
