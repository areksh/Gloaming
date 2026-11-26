# Orbital elements fetcher

Fetches CelesTrak's `stations` and `visual` groups every two hours, plus the
supplemental Starlink list whenever CelesTrak's directory says that list has
changed, and publishes `sats.json` to R2, where the CDN serves it to every
install.

It exists because **Cloudflare's network cannot reach CelesTrak**. Three
attempts from Workers, preview and production alike, each returned `HTTP 522`
after a 24-second timeout, while the same URL answered an ordinary domestic
connection in under two seconds in the same minute. A Worker's egress address
cannot be chosen on any plan, so the fetch had to move to a host with an
address of its own. See ADR-0008 and issue 11 in `docs/architecture.md`.

Everything else is unchanged: R2 is still the fan-out, the app still reads
`sats.json` through the manifest, and this writes its own health record into the
same bucket so the Worker keeps composing it into `health.json` without knowing
where it came from.

**This holds no local state.** The circuit breaker, the health record and the
published document all live in R2, so the machine running it is disposable and
`/opt` can stay read-only.

## Build

```sh
cd fetcher
npm install
npm test && npm run typecheck
npm run build        # -> dist/gloaming-elements.mjs, about 24 KB
```

One self-contained ESM file. The deployed host needs Node and nothing else - no
package manager, no `node_modules`, no source tree, nothing to keep patched but
Node itself.

---

# Deploying to a server

Written for a Debian or Ubuntu host with root and systemd. Everything below is
run as root unless it says otherwise.

## 0. Check the host can actually reach CelesTrak

Do this first. It is the entire reason this component exists, and if it fails
here there is no point continuing.

```sh
curl -sS -o /dev/null -w '%{http_code} in %{time_total}s\n' \
  -A 'Gloaming/0.1 (+https://github.com/areksh/Gloaming)' \
  'https://celestrak.org/'
```

Expect `200` in about a second. A `522`, or a timeout of roughly 24 seconds,
means this host is no better placed than Cloudflare was and the rest of this is
pointless.

**Their front page, deliberately, not the elements themselves.** What failed
from Cloudflare was the connection, not the query - a 522 means the network
could not open one - so any URL on that host settles it. Asking for the data
here would spend one of the downloads their policy allows per two-hour update,
and step 9 would then be a second download of the same file inside the same
window, which is what "only once per update" forbids. This way the whole
install costs exactly one update's worth of data, in step 9, and the timer
spaces everything after that.

If the host is shared, be aware that the address may not be yours alone: a
`403` in step 9 means "no new data since your last download", which on a first
run suggests someone else on the same address has been asking.

## 1. Node

**Version 18 or newer**, and check rather than assume - a host that is not
yours to reinstall is exactly the one with an unexpected version.

```sh
node --version           # v18.x or later
command -v node          # note the absolute path; the unit file needs it
```

18 is the floor because that is when `fetch` arrived. 20 or newer is worth
having if the choice is yours, being the oldest release still supported
upstream, but nothing here needs it: on 18 the programme supplies its own Web
Crypto, which only became a global in Node 19.

If there is no Node at all, `apt-get install -y nodejs` is the quickest route
and its version is whatever the distribution ships. Reach for NodeSource only
if that turns out to be older than 18. Not `nvm`: the service account below has
no login shell, so a per-user version manager would never be on its path.

## 2. A user that owns nothing

```sh
useradd --system --shell /usr/sbin/nologin --home-dir /opt/gloaming \
        --comment 'Gloaming elements fetcher' gloaming
```

`--system` keeps it out of the normal UID range and out of login screens;
`--shell /usr/sbin/nologin` means nobody can log in as it even if a password is
somehow set. It deliberately gets no `--create-home`: the directory is made
below and owned by **root**, not by this account, so the service cannot modify
the code it runs.

## 3. Directories

```sh
install -d -o root -g root -m 0755 /opt/gloaming
install -d -o root -g root -m 0750 /etc/gloaming
```

## 4. The programme

From your workstation, in the repository:

```sh
cd fetcher && npm run build
scp dist/gloaming-elements.mjs root@your-host:/opt/gloaming/
```

Then on the host:

```sh
chown root:root /opt/gloaming/gloaming-elements.mjs
chmod 0644      /opt/gloaming/gloaming-elements.mjs
```

Root-owned and world-readable: the service account reads it and cannot write
it, so a compromise of that account cannot rewrite what runs next time.

## 5. R2 credentials

In the Cloudflare dashboard: **R2** > **API** > **Manage API tokens** >
**Create API token**.

- Permissions: **Object Read & Write**
- Scope it to the `gloaming-data` bucket specifically, not the whole account
- TTL: whatever you are willing to rotate

You get an **Access Key ID**, a **Secret Access Key** (shown once), and an
endpoint URL of the form `https://<id>.r2.cloudflarestorage.com`.

**`R2_ACCOUNT_ID` is that `<id>` on its own** - the 32 hex characters before
`.r2`, with no scheme and no trailing path. It is your Cloudflare account ID,
the same one `wrangler whoami` prints. The endpoint is assembled from it, so
pasting the whole URL builds a nonsense hostname; the fetcher checks the format
and says so rather than letting you find out from a DNS error.

The token needs object read and write, not admin: this reads and writes the
breaker flag, its own record of the last trip, the health record and its record
of having told you a source is failing (`internal/alerted/`), writes
`sats.json`, and deletes the first two when the breaker clears and the last
once you have been told the source recovered. It cannot create or delete
buckets.

## 6. Configuration

```sh
cat > /etc/gloaming/elements.env <<'EOF'
R2_ACCOUNT_ID=your-account-id
R2_ACCESS_KEY_ID=your-access-key-id
R2_SECRET_ACCESS_KEY=your-secret-access-key
R2_BUCKET=gloaming-data

# Optional. Without a topic the fetcher stays silent and only the health
# record in R2 says anything, which nobody sees unless they look.
NTFY_BASE_URL=https://ntfy.sh
NTFY_TOPIC=
EOF

chown root:root /etc/gloaming/elements.env
chmod 0600      /etc/gloaming/elements.env
```

Root-owned and unreadable by anyone else, including the service account.
systemd reads it as root and passes the values in *before* dropping to the
`gloaming` user, so the file never has to be readable by the account that uses
it.

Use the same ntfy topic as the Worker if you want both to reach the same phone.

The three CelesTrak URLs are built in and need no configuration.
`CELESTRAK_STATIONS_URL`, `CELESTRAK_VISUAL_URL` and `CELESTRAK_STARLINK_URL`
override them, which exists for testing the breaker against a URL that is not
CelesTrak's - a deliberate bad request to CelesTrak is precisely what their usage
policy warns against. Nothing else should set them: they are also how somebody
quietly points the fetch at the wrong thing.

`CELESTRAK_SUPPLEMENTAL_DIRECTORY_URL` is the fourth, and also built in:
CelesTrak's directory of supplemental files, which says when each last changed.
The fetcher asks it before the Starlink list and asks for the list only when
the directory shows a change since the list was last read (ADR-0018). Set it to
`off` to ask for the list on every run instead, as the fetcher did before. That
is for the day the directory's format moves and trains are wanted while the
parser is put right, and for nothing else: asking every run is what earned a
403, and with it two days of no elements at all.
It is a secret in the sense that anyone who knows the topic name can read and
post to it.

The CelesTrak URLs and the User-Agent have sensible defaults compiled in and
only need setting here if they move. If you do set them, `celestrak.org` over
HTTPS exactly: a `.com` or `.net` answers with a redirect, which trips the
breaker by design.

## 7. The service and its timer

```sh
cat > /etc/systemd/system/gloaming-elements.service <<'EOF'
[Unit]
Description=Fetch CelesTrak orbital elements and publish sats.json to R2
Documentation=https://github.com/areksh/Gloaming
After=network-online.target
Wants=network-online.target

[Service]
Type=oneshot
User=gloaming
Group=gloaming
EnvironmentFile=/etc/gloaming/elements.env
ExecStart=/usr/bin/node /opt/gloaming/gloaming-elements.mjs
TimeoutStartSec=180

# It writes nothing locally - all state is in R2 - so it can be locked down
# hard. Note MemoryDenyWriteExecute is deliberately absent: Node's JIT needs
# writable-executable pages and the service will not start without them.
NoNewPrivileges=true
PrivateTmp=true
PrivateDevices=true
ProtectSystem=strict
ProtectHome=true
ProtectKernelTunables=true
ProtectKernelModules=true
ProtectControlGroups=true
RestrictAddressFamilies=AF_INET AF_INET6
RestrictNamespaces=true
RestrictSUIDSGID=true
LockPersonality=true
CapabilityBoundingSet=
SystemCallFilter=@system-service
SystemCallErrorNumber=EPERM

[Install]
WantedBy=multi-user.target
EOF

cat > /etc/systemd/system/gloaming-elements.timer <<'EOF'
[Unit]
Description=Fetch CelesTrak orbital elements every two hours

[Timer]
# Two hours since the last run *finished starting*, not two hours past the
# hour. CelesTrak's policy caps polling at once per two hours, and this makes
# that a property of the timer rather than something the operator has to keep
# track of: a run you trigger by hand pushes the next scheduled one out, so the
# two can never land close together.
#
# OnCalendar was the obvious choice and is wrong here twice over. It is
# reckoned in *local* time, so at the autumn clock change the interval between
# two consecutive fires is one real hour, which breaks the cap on precisely the
# night nobody is watching. And it takes no account of manual runs at all.
OnUnitActiveSec=2h
# Seeds the cycle: without this, a timer whose service has never run has
# nothing to count from and would sit there for ever.
OnActiveSec=2h
# Only ever adds to the interval, so it cannot undercut the cap. Keeps every
# deployment of this off the same instant.
RandomizedDelaySec=300
Unit=gloaming-elements.service

[Install]
WantedBy=timers.target
EOF

systemctl daemon-reload
systemctl enable gloaming-elements.timer
```

Enabled but **not started** - that happens in step 10, after the verification
run, so the first scheduled fetch is a clean two hours after it.

Check the `ExecStart` path matches what `command -v node` printed in step 1.

## 8. Clear the breaker

**The breaker is currently tripped**, from the Cloudflare attempts that led to
all this. Until it is cleared the fetcher will refuse to query - correctly, and
by design - and the first run will report `did not publish: celestrak breaker
tripped at ...`.

Do this only once step 0 has succeeded on the host, since that is the
investigation the manual reset is supposed to follow. (A flag more than two days
old no longer holds, so the first run would try CelesTrak anyway; clearing it
makes that the deliberate act it should be.) From a machine with `wrangler`
authenticated:

```sh
npx wrangler r2 object delete gloaming-data/internal/breaker/celestrak.json --remote
```

## 9. Verify

Run it once by hand rather than waiting for the timer. **This is the first and
only time the install asks CelesTrak for data**, which is why the timer is
started after it rather than before - two hours are counted from here:

```sh
systemctl start gloaming-elements.service
systemctl status gloaming-elements.service
journalctl -u gloaming-elements.service -n 30 --no-pager
```

A good run logs `published sats.json with N satellites and M Starlink train(s)`
and exits 0. N should be somewhere around 170 - roughly 20 in `stations` and 155
in `visual`, minus the overlap - plus two per train. **M is usually 0**, and that
is not a fault: a launch is a train for a few nights and then spreads out, so
most runs find none.

A bad run logs `did not publish sats.json: ...` and exits 1, which `systemctl
status` shows in red. The message says which of three things went wrong
(a failure of the supplemental list alone is different, and is described after
the list):

- **A non-200 from CelesTrak** - `celestrak breaker tripped at ...: HTTP 503
  from ...`. The breaker has tripped, and says when it will try again on its
  own; see Operations below.
- **Nothing answered at all** - `could not reach <url>: <reason>`, where the
  reason is what the network actually reported: `connect ECONNREFUSED ...`, a
  connect timeout, `getaddrinfo ENOTFOUND ...`, or `The operation was aborted
  due to timeout` when no answer came within the fetcher's own limit (30
  seconds a request; see `src/budget.ts`, which keeps a whole run inside
  `TimeoutStartSec`). No response arrived, so this is not the signal
  CelesTrak's policy is about, the breaker is untouched, and the next timer run
  tries again unaided. Usually the upstream is down; check whether the host can
  reach it at all before assuming it is this machine. On the breaker's two-day
  retry the attempt is written down before the request goes out, so it counts
  even if the run is stopped while waiting. A request the run has no time
  left for is not started at all, logs `did not ask <url>: no time left in
  the run`, and is treated the same way. That is checked before a retry is
  written down, so a run already out of time does not spend it.
- **R2** - `R2 GET|PUT <key> returned <status>` when the bucket refused the
  request (check the credentials, the token's permissions and the bucket name),
  or `R2 <op> <key> could not be sent: <reason>` when it never left the host.
  When the write that failed was a trip, tried three times, the run says
  `celestrak breaker could not be recorded, and the next run will ask
  celestrak.org again: ...` and pushes the same: nothing stopped, so look at
  R2 before the timer comes round.

When it is the supplemental Starlink list that fails - the last of the three
requests, so `stations` and `visual` are already in hand - the run logs
`published sats.json ...` **and** `published without fresh trains: ...`, and
exits 1. The station and the bright catalogue go out fresh; the trains, and the
elements of their two ends, are carried forward unchanged from the `sats.json`
already in the bucket, but only while they were read from the supplemental list
less than twelve hours ago (the document's `trains_read`). Past that it goes out
with no trains. Everything else is as for any other failure: a non-200 trips the
breaker, the health record says `celestrak` is failing, and the maintainer is
told. A `403` here usually means only that the list has not changed since it was
last downloaded.

Most runs do not ask for the supplemental list at all, and log `the
supplemental Starlink list has not changed since it was last read; not asked
for` before `published sats.json ...`, exiting 0. That is the ordinary case:
the list changes on a schedule of its own, CelesTrak refuses a second download
of a copy it has already served, and the directory is how the fetcher knows
not to ask. The trains already published are carried forward under the same
twelve-hour limit.

If the directory answers but cannot be understood - not JSON, no `starlink.csv`
entry, or a time not in the form `2026 Nov 26 17:43:31 UTC` - the run logs
`published without fresh trains: the supplemental directory ... did not say
when starlink last changed, so the list was not asked for` and exits 1. Nothing
was refused, so the breaker stays closed and the next run asks again; but it
will go on failing until `src/supplemental.ts` reads what CelesTrak now sends,
and the trains lapse after twelve hours. A non-200 from the directory is a
refusal like any other and trips the breaker.

A run may also log `no trains this run: ...` and still exit 0. That means the
supplemental document answered 200 but could not be parsed, which costs that
cycle its trains and nothing else - the station and the bright catalogue are
published as usual. Worth reading if it persists, because it means the
supplemental format has moved.

Then confirm the object is really there, from your workstation:

```sh
npx wrangler r2 object get gloaming-data/v1/sats.json --pipe --remote | head -c 300
```

And that the Worker has picked the health record up - it recomposes
`health.json` every few minutes:

```sh
npx wrangler r2 object get gloaming-data/v1/health.json --pipe --remote |
  python3 -c 'import json,sys; print(json.load(sys.stdin)["sources"]["celestrak"])'
```

## 10. Start the timer

```sh
systemctl start gloaming-elements.timer
systemctl list-timers gloaming-elements.timer
```

`NEXT` should be about two hours away, and never less - both the seed and the
repeat are reckoned from the last time the service actually ran, so the
verification run in step 9 has already pushed it out.

## Operations

**Reading the logs.** `journalctl -u gloaming-elements.service --since today`.
Each run is two lines at most; there is nothing to rotate and no log file to
manage.

**Running one by hand.** `systemctl start gloaming-elements.service`. Safe to
do whenever: the timer counts two hours from the last run whatever triggered
it, so an ad-hoc run pushes the next scheduled one out rather than doubling up
against it. Confirm with `systemctl list-timers gloaming-elements.timer`.

**The breaker has tripped.** Any non-200 from CelesTrak stops all further
querying until a human clears it, or for two days, whichever comes first. That
is their policy's single most important requirement, and it is deliberate
rather than an inconvenience. Find out what happened first - the alert and the
health record both carry the code and the URL - and only then, from a machine
with `wrangler` authenticated:

```sh
npx wrangler r2 object delete gloaming-data/internal/breaker/celestrak.json --remote
```

The next timer run will query again, and pushes `breaker cleared by hand` -
it cannot see the delete itself, so that arrives with the run rather than the
command. Left alone, the first run two days after the trip lets one request
through, pushing `breaker trying again` first: a 200 deletes the flag, pushes
`breaker cleared itself` and publishes as normal; a refusal pushes `breaker
tripped again` and no answer pushes `breaker got no answer`, and both hold it
for another two days (ADR-0015). Leave
`internal/breaker-known/celestrak.json` alone: it is how a reset by hand is
told apart from a breaker that never tripped. `sats.json` keeps serving its last good copy
throughout, and elements stay usable for days, so a tripped breaker degrades
pass prediction rather than breaking it.

A site coming back from an outage will often answer 5xx for a while before it is
really back, which trips the breaker as designed - and a retry two days on that
lands in that window costs another two days. Check the URL by hand and clear the
flag once it answers 200, rather than clearing it the moment the site starts
responding at all.

**Comets.** From Phase 5 the same run also publishes `comets.json`, from the
Minor Planet Center and COBS. It needs no configuration: both URLs have
defaults, they use the same `USER_AGENT`, and there is no breaker to clear (see
ADR-0010). It is deliberately **not** on the two-hourly cadence - a run leaves
the document alone unless it is at least eleven hours old, so both hosts are
asked twice a day. Ten runs in twelve therefore log `comets.json is still
current` and do nothing, which is the expected output rather than a fault.

Twice a day is set by what can reach a phone, not by what the hosts allow: COBS
states no rate limit, but the app's calendar poller sleeps up to twelve hours
and the object is cached at the edge for six, so fetching more often cannot
arrive any sooner. COBS data is CC BY-NC-SA 4.0 and `comets.json` carries the
required credit in an `attribution` block.

A comet run that fails does not fail the satellites, or the reverse: the two
share only the bucket, and each records its own health under its own source
name. `health.json` gains a `comets` entry alongside `celestrak`.

**Updating.** Rebuild, copy, done - there is no migration and no local state:

```sh
cd fetcher && npm run build
scp dist/gloaming-elements.mjs root@your-host:/opt/gloaming/
```

**Pausing it.** `systemctl disable --now gloaming-elements.timer`. The app
carries on with the elements it holds and quietly stops predicting once they
are too old to trust.

**Removing it entirely.**

```sh
systemctl disable --now gloaming-elements.timer
rm /etc/systemd/system/gloaming-elements.{service,timer}
systemctl daemon-reload
rm -rf /opt/gloaming /etc/gloaming
userdel gloaming
```

Then revoke the R2 API token in the dashboard, which is the only part that
outlives the host.
