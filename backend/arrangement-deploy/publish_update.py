"""Publish an APK that an operator already verified."""

import argparse
import json
import sys
from pathlib import Path

if Path(__file__).resolve().parent.name == "arrangement-deploy":
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from apk_release import publish


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--directory", type=Path, default=Path("/var/lib/iag-mobile-files"))
    args = parser.parse_args()
    try:
        record, _ = publish(args.apk, args.directory, args.version_code, args.version_name, args.sha256)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    print(json.dumps(record))
