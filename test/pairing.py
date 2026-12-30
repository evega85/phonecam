"""Pairing against the test server: only a tap gives the code, once, to the one who asked."""
import http.client, json, time
def call(method, path, host="127.0.0.1", **headers):
    c = http.client.HTTPConnection("127.0.0.1", 18555, timeout=5)
    c.request(method, path, headers={"Host": host, **headers}); r = c.getresponse(); return r.status, r.read().decode()
def ends(token):
    for _ in range(30):
        a = json.loads(call("GET", "/pair/" + token)[1])
        if a["answer"] != "wait": return a
        time.sleep(.1)
s, b = call("POST", "/pair?name=good%0Aone%3Cb%3E"); q = json.loads(b)
assert s == 200 and 10 <= q["number"] <= 99 and "code" not in b
assert json.loads(call("GET", "/pair/" + q["token"])[1]) == {"answer": "wait"}, "nothing before the tap"
assert json.loads(call("GET", "/pair/" + "a" * 16)[1]) == {"answer": "gone"}, "a guessed token"
assert ends(q["token"]) == {"answer": "yes", "code": "testcode"}
assert json.loads(call("GET", "/pair/" + q["token"])[1]) == {"answer": "gone"}, "only once"
assert call("POST", "/pair?name=good", "evil.example")[0] == 403, "web page with its own name"
assert call("POST", "/pair?name=good", Origin="http://evil.example")[0] == 403, "web page"
q = json.loads(call("POST", "/pair?name=bad")[1])
assert ends(q["token"]) == {"answer": "no"}
assert call("POST", "/pair?name=good")[0] == 429, "quiet for a while after a refusal"
