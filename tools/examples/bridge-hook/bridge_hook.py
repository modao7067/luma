import sys
from pathlib import Path

_HOOK_DIR = Path(__file__).resolve().parent


def register(base=None, server=None, session_dir=""):
    if str(_HOOK_DIR) not in sys.path:
        sys.path.insert(0, str(_HOOK_DIR))
    import reasoning_translate
    reasoning_translate.install_hook(base_module=base)
