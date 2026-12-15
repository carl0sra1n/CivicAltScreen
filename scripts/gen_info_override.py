#!/usr/bin/env python3
import argparse
import plistlib
import uuid


def main():
    p = argparse.ArgumentParser(description="Add secondary cluster display to jmcs /info bplist")
    p.add_argument("--in", dest="inp", required=True, help="Original /info binary plist dumped by jmcs")
    p.add_argument("--out", dest="out", required=True, help="Output override binary plist")
    p.add_argument("--width", type=int, default=584)
    p.add_argument("--height", type=int, default=192)
    p.add_argument("--fps", type=int, default=60)
    p.add_argument("--safe-x", type=int, default=210)
    p.add_argument("--safe-y", type=int, default=10)
    p.add_argument("--safe-w", type=int, default=374)
    p.add_argument("--safe-h", type=int, default=172)
    p.add_argument("--main-fps", type=int, default=60, help="Main display maxFPS (default: 60)")
    p.add_argument("--main-w-mm", type=int, default=175, help="Main display widthPhysical mm (default: 175)")
    p.add_argument("--main-h-mm", type=int, default=105, help="Main display heightPhysical mm (default: 105)")
    args = p.parse_args()

    with open(args.inp, "rb") as f:
        d = plistlib.load(f)

    if d.get("displays"):
        if args.main_fps is not None:
            d["displays"][0]["maxFPS"] = args.main_fps
        if args.main_w_mm is not None:
            d["displays"][0]["widthPhysical"] = args.main_w_mm
        if args.main_h_mm is not None:
            d["displays"][0]["heightPhysical"] = args.main_h_mm

    # Keep fixed UUID 0b60dd42-8596-4d5d-bf4f-42feeef1ea4e so hook.c recognizes SETUP 111
    d["displays"].append({
        "features": 0,
        "widthPixels": args.width,
        "heightPixels": args.height,
        "widthPhysical": 112,
        "heightPhysical": 37,
        "maxFPS": args.fps,
        "uuid": "0b60dd42-8596-4d5d-bf4f-42feeef1ea4e",
        "initialURL": "maps:/car/instrumentcluster/map",
        "viewAreas": [{
            "originXPixels": 0,
            "originYPixels": 0,
            "widthPixels": args.width,
            "heightPixels": args.height,
            "safeArea": {
                "originXPixels": args.safe_x,
                "originYPixels": args.safe_y,
                "widthPixels": args.safe_w,
                "heightPixels": args.safe_h,
            },
        }],
    })

    with open(args.out, "wb") as f:
        plistlib.dump(d, f, fmt=plistlib.FMT_BINARY)

    print(f"Wrote {args.out} ({len(d['displays'])} displays, cluster={args.width}x{args.height}@{args.fps})")


if __name__ == "__main__":
    main()
