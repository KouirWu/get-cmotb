import os, sys, json, time
sys.path.insert(0, os.path.dirname(__file__))
from legacy_client import LegacyEzvizCamera
cam = LegacyEzvizCamera("169.254.31.179", "169.254.31.178", os.environ["EZVIZ_VERIFY_CODE"])
t0 = time.time()
before = cam.read_camera_param()
recs = [json.loads(l) for l in open(os.path.join(os.path.dirname(__file__), "..", "evidence", "sdk_win_mitm3_frames.jsonl"))]
payload = bytes.fromhex([r for r in recs if r["conn"] == 3 and r["dir"] == "c2s"][0]["hex"])[32:]
print("wire read len", len(before), "mode@72", before[72], "identical to SDK SET payload:", before == payload)
# no-op write of the identical record (does not change any camera state)
cam.write_camera_param(before)
after = cam.read_camera_param()
print("no-op 1068 write acknowledged; read-back identical:", after == before, "mode", after[72], "elapsed %.2fs" % (time.time() - t0))
