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
    p.add_argument("--fps", type=int, default=30)
    p.add_argument("--safe-x", type=int, default=40)
    p.add_argument("--safe-y", type=int, default=18)
    p.add_argument("--safe-w", type=int, default=504)
    p.add_argument("--safe-h", type=int, default=146)
    p.add_argument("--main-fps", type=int, default=None, help="Optional override for main display maxFPS")
    args = p.parse_args()

    with open(args.inp, "rb") as f:
        d = plistlib.load(f)

    if args.main_fps is not None and d.get("displays"):
        d["displays"][0]["maxFPS"] = args.main_fps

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
