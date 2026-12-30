"""Exercise phone UI rejection through the desktop pairing command."""

import argparse
import contextlib
import re
import secrets

from run import APP, Device, compare_code, connector, require, wait_until


def reject(device):
    with contextlib.ExitStack() as stack:
        app, check_app = device.test(stack, APP, "LanRejectionTest")

        def ready_state():
            if app.poll() is not None:
                check_app()
            return device.read("ready")

        ready = wait_until(ready_state, timeout=40)
        require(ready["lan"], "LAN window required")
        try:
            compare_code(connector(device), ready, lambda code: device.command("reject", code), reject=True)
        finally:
            device.command("stop")
            check_app()
        print(device.run, "the phone rejected the comparison and the connector closed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--emulator-peer", help="use the same virtual LAN peer as run.py")
    args = parser.parse_args()
    if args.emulator_peer:
        require(args.serial != args.emulator_peer and
                all(re.fullmatch(r"emulator-[0-9]+", s) for s in (args.serial, args.emulator_peer)),
                "use two disposable emulators")
    reject(Device(args, secrets.token_hex(6)))
