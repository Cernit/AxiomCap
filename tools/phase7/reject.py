"""Exercise phone UI rejection through the pinned desktop web connector."""

import argparse
import contextlib
import secrets

from run import APP, Device, require, wait_until, web_connection


def reject(device):
    with contextlib.ExitStack() as stack:
        app, check_app = device.test(stack, APP, "LanRejectionTest")

        def ready_state():
            if app.poll() is not None:
                check_app()
            return device.read("ready")

        ready = wait_until(ready_state, timeout=40)
        require(ready["lan"], "LAN window required")
        web, _ = web_connection(device, stack, ready)
        code = web.call("pair", {"client": "web"})["code"]
        pending = web.call("capabilities", expected=403)
        require(pending.get("error") == "needs_device_action", "not pending")
        device.command("reject", code)
        try:
            denied = web.call("capabilities", expected=401)
            require(denied.get("error") == "unauthorized", "not denied")
        finally:
            device.command("stop")
            check_app()
        print(device.run, "pending 403, first request after UI rejection 401 unauthorized")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.set_defaults(emulator_peer=None)
    reject(Device(parser.parse_args(), secrets.token_hex(6)))
