import os
import stat
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).absolute().parent))


def _load_user_bridge_hook(session_dir=None):
    env_path = os.environ.get("LUMA_BRIDGE_HOOK")
    if env_path is not None:
        stripped = env_path.strip()
        if not stripped or stripped.lower() in ("0", "false", "off", "none"):
            return False
        candidates = [Path(stripped)]
    else:
        candidates = []
        if session_dir:
            try:
                candidates.append(Path(session_dir).resolve().parent / "bridge_hook.py")
            except OSError:
                pass
        try:
            candidates.append(Path.home() / ".luma" / "bridge_hook.py")
        except RuntimeError:
            pass
    uid = os.geteuid() if hasattr(os, "geteuid") else None
    allowed_uids = None
    if uid is not None:
        allowed_uids = {0, uid}
        anchors = []
        if session_dir:
            anchors.append(Path(session_dir))
        try:
            anchors.append(Path.home())
        except RuntimeError:
            pass
        for anchor in anchors:
            try:
                allowed_uids.add(anchor.stat().st_uid)
            except OSError:
                pass
    for path in candidates:
        try:
            st = path.stat()
        except OSError:
            continue
        if not stat.S_ISREG(st.st_mode):
            continue
        if (st.st_mode & 0o002) != 0:
            continue
        if allowed_uids is not None and st.st_uid not in allowed_uids:
            continue
        try:
            import importlib.util
            spec = importlib.util.spec_from_file_location("_luma_user_bridge_hook", str(path))
            if spec is None or spec.loader is None:
                return False
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)
            register = getattr(mod, "register", None)
            if callable(register):
                import luma_cli.base as base_mod
                import luma_cli.server as server_mod
                register(base=base_mod, server=server_mod, session_dir=str(session_dir or ""))
            return True
        except Exception:
            return False
    return False


from luma_cli.server import serve

if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit("Usage: main.py PORT PRIVATE_TOKEN SESSION_DIRECTORY")
    _load_user_bridge_hook(sys.argv[3])
    serve(*sys.argv[1:])
