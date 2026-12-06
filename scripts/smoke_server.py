import json, urllib.request, uuid, hashlib, time

B = "http://127.0.0.1:8787"
def call(method, path, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(B+path, data=data, method=method,
        headers={"Content-Type":"application/json", **({"Authorization":"Bearer "+token} if token else {})})
    try:
        with urllib.request.urlopen(req) as r: return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")

def check(name, cond, extra=""):
    print(("PASS " if cond else "FAIL ")+name, extra)
    if not cond: raise SystemExit(1)

s, h = call("GET", "/health"); check("health", s==200 and h["ok"] and h["devAuth"], str(h))
suffix = uuid.uuid4().hex[:6]
s, auth = call("POST", "/auth/dev", {"name":f"papa-{suffix}", "signPub":"PSIGN","encPub":"PENC"})
check("dev login", s==200 and auth["token"], str(auth))
ptok, pid = auth["token"], auth["parentId"]
s, other = call("POST", "/auth/dev", {"name":f"stranger-{suffix}", "signPub":"XS","encPub":"XE"})
s, fam = call("POST", "/families", {}, ptok); check("create family", s==200 and fam["familyId"], str(fam))

dev = str(uuid.uuid4())
s, pair = call("POST", "/pairing", {"deviceId":dev,"deviceName":"たろう","signPub":"DSIGN","encPub":"DENC"})
check("pairing start", s==200 and pair["code"], str(pair))
fp_expected = hashlib.sha256(b"DSIGN.DENC").hexdigest()
check("fingerprint formula", pair["fingerprint"]==fp_expected, pair["fingerprint"])
s, st = call("GET", f"/pairing/status?code={pair['code']}&deviceId={dev}")
check("pairing waiting", st.get("status")=="waiting", str(st))
s, claim = call("POST", "/pairing/claim", {"code":pair["code"]}, ptok)
check("claim returns pubs+fp", s==200 and claim["fingerprint"]==fp_expected, str(claim))
s, conf = call("POST", "/pairing/confirm", {"code":pair["code"], "parentPubsJson": json.dumps({"parentId":pid,"signPub":"PSIGN","encPub":"PENC","mac":"dummy"})}, ptok)
check("confirm", s==200, str(conf))
s, st = call("GET", f"/pairing/status?code={pair['code']}&deviceId={dev}")
check("device gets token once", st.get("status")=="claimed" and st.get("deviceToken"), str(st))
dtok = st["deviceToken"]
s, st2 = call("GET", f"/pairing/status?code={pair['code']}&deviceId={dev}")
check("token not twice", s==404, f"{s} {st2}")

s, r = call("POST", "/calls", {"to":pid, "sealedOffer":"SEALED"}, dtok)
check("device->parent call", s==200 and r.get("callId"), str(r))
s, r = call("POST", "/calls", {"to":other["parentId"], "sealedOffer":"SEALED"}, dtok)
check("cross-family call rejected", s==500 or s==403, f"{s} {r}")
s, r = call("POST", "/heartbeat", {"battery":55,"powerSave":False,"mode":"kiosk"}, dtok)
check("heartbeat", s==200 and r["ok"], str(r))
s, r = call("GET", f"/device-state?deviceId={dev}", token=ptok)
check("device state visible", s==200 and r["state"]["battery"]==55, str(r))
s, r = call("PUT", "/config", {"deviceId":dev,"sealedConfig":"CFG1","version":1}, ptok)
check("put config v1", s==200 and r["ok"], str(r))
s, r = call("PUT", "/config", {"deviceId":dev,"sealedConfig":"CFG0","version":1}, ptok)
check("stale config rejected", r.get("ok") is False, str(r))
s, r = call("GET", "/config", token=dtok)
check("device fetches config", r["config"]["sealedConfig"]=="CFG1", str(r))
s, r = call("POST", "/locate", {"deviceId":dev,"signedRequest":"SIGNED"}, ptok)
check("start locate", s==200 and r["sessionId"] and r["leaseSec"]==45, str(r))
sid = r["sessionId"]
s, r = call("GET", "/locate/active", token=dtok)
check("device sees locate", r["locate"]["sessionId"]==sid, str(r))
s, r = call("POST", f"/locate/{sid}/fix", {"sealedByParent":{pid:"SEALEDLOC"},"measuredAt":int(time.time()*1000)}, dtok)
check("locate fix lease", s==200 and r["stop"] is False and r["leaseRemainingSec"]>0, str(r))
s, r = call("POST", f"/locate/{sid}/end", {}, ptok)
check("locate end", r.get("ok"), str(r))
s, r = call("POST", f"/locate/{sid}/fix", {"sealedByParent":{pid:"X"},"measuredAt":124}, dtok)
check("fix after end stops", r.get("stop") is True, str(r))
s, r = call("GET", f"/locations?deviceId={dev}&kinds=live", token=ptok)
check("parent reads own sealed live loc", r["locations"] and r["locations"][0]["sealed"]=="SEALEDLOC", str(r))
s, r = call("GET", "/ice-servers", token=ptok)
check("ice servers include local TURN", any("10.0.2.2:3478" in str(u) for srv in r["iceServers"] for u in srv.get("urls",[])), str(r))
s, r = call("GET", "/family", token=ptok)
check("family members", len(r["members"])==2, str(r))
s, r = call("GET", "/family")
check("unauthorized rejected", s==401, f"{s}")
print("ALL PASS")
