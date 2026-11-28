import os
import sys
import struct
import zlib
import math
from PIL import Image, ImageDraw

VPAK_DIR = r"C:\Users\Ahmed\Zomboid\mods\PZViewpointOptimizer\42\media\vpak"
OUT_DIR = r"C:\Users\Ahmed\.gemini\antigravity\brain\c9122233-91d1-4e78-aea7-128261deb3d1\scratch"

def verify():
    mesh_path = os.path.join(VPAK_DIR, "vpak_meshes.bin")
    data = open(mesh_path, "rb").read()
    magic = data[:8]
    assert magic == b"VPAK2MSH", f"Bad magic: {magic}"
    version, model_cnt, tex_cnt, tot_v, tot_i, crc_stored, dir_off, np_off, vb_off, ib_off = struct.unpack_from(
        "<IIIIIIQQQQ", data, 8
    )
    assert version == 3, f"Expected VPAK3 version=3, got {version}"
    print(f"Header: ver={version}, models={model_cnt}, uniqueTextures={tex_cnt}, verts={tot_v}, indices={tot_i}")
    crc_calc = zlib.crc32(data[64:]) & 0xFFFFFFFF
    assert crc_calc == crc_stored, f"CRC mismatch: calc={crc_calc:#x}, stored={crc_stored:#x}"
    print(f"CRC32 verified: {crc_calc:#010x}")

    # Verify all vpak_tex_NN.bin chunks cover 0..tex_cnt contiguously
    seen_tex = {}
    chunk_idx = 0
    while True:
        tp = os.path.join(VPAK_DIR, f"vpak_tex_{chunk_idx:02d}.bin")
        if not os.path.isfile(tp):
            break
        td = open(tp, "rb").read()
        assert td[:8] == b"VPAK3TEX", f"Bad tex magic in {tp}"
        tver, start_t, cnt_t, _, tsize = struct.unpack_from("<IIIIQ", td, 8)
        assert tver == 3 and tsize == len(td), f"Bad tex header in {tp}"
        for j in range(cnt_t):
            foff, tbytes, tw, th = struct.unpack_from("<QIHH", td, 32 + j * 16)
            assert tw % 32 == 0 and th % 32 == 0 and tw + 32 <= 2048 and th + 32 <= 2048
            expected = sum(((max(4, tw >> m) + 3) // 4) * ((max(4, th >> m) + 3) // 4) * 16 for m in range(4))
            assert tbytes == expected, f"Tex {start_t+j} size {tbytes} != expected {expected}"
            assert foff + tbytes <= len(td), f"Tex {start_t+j} OOB in {tp}"
            seen_tex[start_t + j] = (tw, th, tbytes)
        chunk_idx += 1
    assert len(seen_tex) == tex_cnt, f"Seen {len(seen_tex)} textures != header {tex_cnt}"
    print(f"Verified {chunk_idx} vpak_tex chunk(s): all {tex_cnt} unique 4-mip BC7 textures valid!")

    entries = {}
    rec_sz = 104
    for i in range(model_cnt):
        off = dir_off + i * rec_sz
        h, noff, nlen = struct.unpack_from("<QII", data, off)
        bmin = struct.unpack_from("<3f", data, off + 16)
        bmax = struct.unpack_from("<3f", data, off + 28)
        tex_id, flags, _, aw, ah = struct.unpack_from("<IHHHH", data, off + 40)
        l0 = struct.unpack_from("<4I", data, off + 52)
        l1 = struct.unpack_from("<4I", data, off + 68)
        l2 = struct.unpack_from("<4I", data, off + 84)
        key = data[np_off + noff : np_off + noff + nlen].decode("utf-8")

        assert tex_id < tex_cnt, f"Bad tex_id {tex_id} for {key}"
        assert (aw, ah) == seen_tex[tex_id][:2], f"Dim mismatch for {key}: {(aw, ah)} vs {seen_tex[tex_id][:2]}"
        for x in bmin + bmax:
            assert math.isfinite(x), f"NaN/Inf bbox in {key}"
        for lod_i, (vo, vc, io, ic) in enumerate((l0, l1, l2)):
            assert vo + vc <= tot_v, f"LOD{lod_i} verts OOB in {key}"
            assert io + ic <= tot_i, f"LOD{lod_i} idx OOB in {key}"
            assert ic % 3 == 0 and ic >= 3, f"LOD{lod_i} bad idx count {ic} in {key}"
            idx_base = ib_off + io * 4
            for ti in (0, ic - 1):
                iv = struct.unpack_from("<I", data, idx_base + ti * 4)[0]
                assert iv < vc, f"Index {iv} >= vCount {vc} in {key} LOD{lod_i}"
        entries[key] = (bmin, bmax, tex_id, flags, 0, 0, aw, ah, l0, l1, l2)

    print(f"All {model_cnt} models passed VPAK3 geometry/bounds/index/texture assertions!")

    # Load binds from vpak package.properties
    binds = {}
    for line in open(os.path.join(VPAK_DIR, "package.properties"), encoding="utf-8"):
        if line.startswith("bind."):
            k, v = line.strip()[5:].split("=", 1)
            binds[k.strip()] = (v.split(",")[0].strip(), float(v.split(",")[1]))

    # Render LOD0, LOD1, LOD2 side-by-side for key furniture sprites!
    test_sprites = [
        ("fixtures_counters_01_45", (0.9, 1.35, -1.5), (0.0, 0.45, 0.0)),
        ("fixtures_counters_01_17", (0.8, 1.35, -1.4), (0.0, 1.85, 0.0)),
        ("fixtures_sinks_01_4",     (0.7, 1.45, -1.2), (0.0, 1.00, 0.0)),
        ("furniture_storage_01_48", (0.9, 1.25, -1.4), (0.0, 0.45, 0.0)),
        ("appliances_cooking_01_0", (0.9, 1.35, -1.5), (0.0, 0.45, 0.0)),
    ]
    # Note: render_vpak renders from REAR-ANGLE too (backside!) to prove back/sides are capped!
    for sp, eye, tgt in test_sprites:
        if sp not in binds or binds[sp][0] not in entries:
            print(f"[SKIP] {sp} not found")
            continue
        mid, yaw = binds[sp]
        ent = entries[mid]
        lods = [ent[8], ent[9], ent[10]]
        render_lods(data, vb_off, ib_off, sp, mid, lods, yaw, eye, tgt)

def read_lod(data, vb_off, ib_off, lod):
    vo, vc, io, ic = lod
    verts = []
    for i in range(vc):
        px, py, pz, nx, ny, nz, u, v, pb = struct.unpack_from("<8fi", data, vb_off + (vo + i) * 36)
        verts.append(((px, py, pz), (nx, ny, nz), (u, v), pb))
    idxs = struct.unpack_from(f"<{ic}I", data, ib_off + io * 4)
    return verts, idxs

def render_lods(data, vb_off, ib_off, sp, mid, lods, yaw_deg, eye, target):
    W, H = 1200, 400
    img = Image.new("RGB", (W, H), (225, 228, 232))
    draw = ImageDraw.Draw(img)

    rad = math.radians(yaw_deg)
    c, s = math.cos(rad), math.sin(rad)
    rot = lambda p: (p[0] * c - p[2] * s, p[1], p[0] * s + p[2] * c)
    fwd = [target[i] - eye[i] for i in range(3)]
    fl = math.sqrt(sum(x * x for x in fwd))
    fwd = [x / fl for x in fwd]
    up0 = (0.0, 1.0, 0.0)
    right = [fwd[1] * up0[2] - fwd[2] * up0[1], fwd[2] * up0[0] - fwd[0] * up0[2], fwd[0] * up0[1] - fwd[1] * up0[0]]
    rl = math.sqrt(sum(x * x for x in right))
    right = [x / rl for x in right]
    up = [right[1] * fwd[2] - right[2] * fwd[1], right[2] * fwd[0] - right[0] * fwd[2], right[0] * fwd[1] - right[1] * fwd[0]]

    # Panel 0..2: Front-angled LOD0, LOD1, LOD2; Panel 3: Backside view of LOD0 to verify manifold cap!
    views = [
        (0, 0, eye, f"LOD0 ({lods[0][3]//3}t)"),
        (1, 1, eye, f"LOD1 ({lods[1][3]//3}t)"),
        (2, 2, eye, f"LOD2 ({lods[2][3]//3}t)"),
        (3, 0, (-eye[0], eye[1], -eye[2]), "LOD0 BACK"),
    ]
    for pidx, lod_idx, cur_eye, label in views:
        ox = pidx * 300
        # Recompute basis if flipped eye
        efwd = [target[i] - cur_eye[i] for i in range(3)]
        efl = math.sqrt(sum(x * x for x in efwd))
        efwd = [x / efl for x in efwd]
        er = [efwd[1] * up0[2] - efwd[2] * up0[1], efwd[2] * up0[0] - efwd[0] * up0[2], efwd[0] * up0[1] - efwd[1] * up0[0]]
        erl = math.sqrt(sum(x * x for x in er))
        er = [x / erl for x in er]
        eu = [er[1] * efwd[2] - er[2] * efwd[1], er[2] * efwd[0] - er[0] * efwd[2], er[0] * efwd[1] - er[1] * efwd[0]]

        verts, idxs = read_lod(data, vb_off, ib_off, lods[lod_idx])
        tris = []
        for t in range(0, len(idxs), 3):
            pts = [rot(verts[idxs[t + k]][0]) for k in range(3)]
            n0 = rot(verts[idxs[t]][1])
            fc = tuple(sum(pts[k][j] for k in range(3)) / 3.0 for j in range(3))
            e1 = tuple(pts[1][j] - pts[0][j] for j in range(3))
            e2 = tuple(pts[2][j] - pts[0][j] for j in range(3))
            fv = (e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2], e1[0] * e2[1] - e1[1] * e2[0])
            pe = tuple(fc[j] - cur_eye[j] for j in range(3))
            sb = (sum(fv[j] * n0[j] for j in range(3)) * sum(fv[j] * pe[j] for j in range(3))) > 0.0
            nl = tuple(-x for x in n0) if sb else n0
            proj, depths, ok = [], [], True
            for p in pts:
                rel = [p[j] - cur_eye[j] for j in range(3)]
                z = sum(rel[j] * efwd[j] for j in range(3))
                if z < 0.1:
                    ok = False
                    break
                proj.append((
                    ox + 150 + sum(rel[j] * er[j] for j in range(3)) / z * 280.0,
                    200 - sum(rel[j] * eu[j] for j in range(3)) / z * 280.0,
                ))
                depths.append(z)
            if not ok:
                continue
            sh = max(0.35, min(1.0, 0.55 + 0.45 * (nl[0] * 0.4 + nl[1] * 0.8 - nl[2] * 0.4)))
            base_col = (145, 110, 75) if lod_idx < 2 else (130, 100, 70)
            scol = tuple(int(v * sh) for v in base_col)
            tris.append((sum(depths) / 3.0, proj, scol))
        tris.sort(key=lambda t: -t[0])
        for _, proj, scol in tris:
            draw.polygon(proj, fill=scol, outline=(45, 45, 50))
        draw.text((ox + 10, 10), f"{sp} | {label}", fill=(10, 10, 15))

    out_p = os.path.join(OUT_DIR, f"vpak_{sp}.png")
    img.save(out_p)
    print(f"Rendered {out_p}")

if __name__ == "__main__":
    verify()
