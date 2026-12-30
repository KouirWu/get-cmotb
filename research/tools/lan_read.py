"""Read-only pyEzvizApi LAN probe (with legacy firmware login patch)."""
import json, os, sys, time
sys.path.insert(0, os.path.dirname(__file__))
import ezviz_legacy_patch; ezviz_legacy_patch.apply_legacy_patch()
from pyezvizapi.streaming.local.hcnetsdk.api import (
    HcNetSdkLanEndpoint, HcNetSdkPurePythonClient, HCNETSDK_CAMERA_PARAM_CFG_DAY_NIGHT_OFFSET,
)
HOST = os.environ.get("EZVIZ_HOST", "169.254.31.179")
LOCAL_IP = os.environ.get("EZVIZ_LOCAL_IP", "169.254.31.178")
SERIAL = os.environ.get("EZVIZ_SERIAL", "CS-C6CN-3B2WFR0120190222CCCHC69634868")
CODE = os.environ["EZVIZ_VERIFY_CODE"]
endpoint = HcNetSdkLanEndpoint(serial=SERIAL, host=HOST, command_port=8000)
client = HcNetSdkPurePythonClient(endpoint, CODE, username="admin", local_ip=LOCAL_IP, timeout=10.0)
out = {"host": HOST, "serial_expected": SERIAL, "time": time.strftime("%Y-%m-%d %H:%M:%S")}
try:
    cfg = client.camera_param_config()
    off = HCNETSDK_CAMERA_PARAM_CFG_DAY_NIGHT_OFFSET
    out["camera_param_config"] = {
        "ok": True, "declared_size": cfg.declared_size, "raw_len": len(cfg.raw),
        "day_night_filter_type": cfg.day_night_filter_type,
        "day_night_raw_72_84": list(cfg.raw[off:off+12]),
        "timed_day_night_active": cfg.timed_day_night_active,
        "brightness": cfg.brightness, "contrast": cfg.contrast, "sharpness": cfg.sharpness, "saturation": cfg.saturation,
        "exposure_mode": cfg.exposure_mode, "white_balance_mode": cfg.white_balance_mode,
        "power_line_frequency_hz": cfg.power_line_frequency_hz,
    }
    open(os.path.join(os.path.dirname(__file__), "..", "evidence", "camera_param_config_before.bin"), "wb").write(cfg.raw)
except Exception as e:
    out["camera_param_config"] = {"ok": False, "error": f"{type(e).__name__}: {e}"}
try:
    ab = client.ipc_front_parameter_ability()
    out["front_parameter_ability"] = {
        "has_camera_para": getattr(ab, "has_camera_para", None),
        "day_night_filter_type_range": getattr(ab, "day_night_filter_type_range", None),
        "day_night_filter_type_options": getattr(ab, "day_night_filter_type_options", None),
        "timed_day_night_supported": getattr(ab, "timed_day_night_supported", None),
    }
except Exception as e:
    out["front_parameter_ability"] = {"ok": False, "error": f"{type(e).__name__}: {e}"}
out["legacy_logins"] = ezviz_legacy_patch.LEGACY_LOGINS
print(json.dumps(out, ensure_ascii=False, indent=2, default=str))
json.dump(out, open(os.path.join(os.path.dirname(__file__), "..", "evidence", "lan_read.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=2, default=str)
