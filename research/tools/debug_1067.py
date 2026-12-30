import os, sys, json, struct
sys.path.insert(0, os.path.dirname(__file__))
import ezviz_legacy_patch; ezviz_legacy_patch.apply_legacy_patch()
from pyezvizapi.streaming.local.hcnetsdk import api as A
ep = A.HcNetSdkLanEndpoint(serial="CS-C6CN-3B2WFR0120190222CCCHC69634868", host="169.254.31.179", command_port=8000)
c = A.HcNetSdkPurePythonClient(ep, os.environ["EZVIZ_VERIFY_CODE"], username="admin", local_ip="169.254.31.178", timeout=10.0)
req = A.ezviz_lan_video_effect_get_config_request(1, 1)
print("req obj:", req)
orig = c.execute_template
def spy(template, **kw):
    print("TEMPLATE cmd=0x%x name=%s tail=%s" % (template.command_id, getattr(template,'name',None), template.body_tail.hex()))
    r = orig(template, **kw)
    resp = r.response
    print("RESP header", resp.header.total_length, hex(resp.header.field_4), hex(resp.header.field_8), hex(resp.header.field_12), "body", len(resp.body))
    print("RESP body hex", resp.body[:64].hex())
    print("REQ frame hex", A.hcnetsdk_command_port_control_frame(session_id=r.login_session.session_id, auth_seed=r.login_session.auth_seed, command_id=template.command_id, key=r.login_session.challenge, local_ip="169.254.31.178", body_tail=template.body_tail).hex())
    return r
c.execute_template = spy
try:
    raw = c.dvr_config(req)
    print("raw len", len(raw), raw[:32].hex())
except Exception as e:
    print("ERR", type(e).__name__, e)
