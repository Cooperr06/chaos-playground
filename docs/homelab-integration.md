# Integration in das Homelab (Raspberry Pi 5)

Dieses Dokument beschreibt den Schnittstellenvertrag zwischen dem **Chaos Playground** und dem produktiven Homelab auf dem Raspberry Pi 5 (`arm64`), damit die Weiterentwicklung und ein späteres Deployment reibungslos zusammenpassen.

---

## 1. Zugang, Domain & Authelia

- **Öffentlicher Aufruf:** `https://chaosplayground.cooperr.de` ist öffentlich ohne VPN über den öffentlichen Reverse-Proxy (`traefik-public`, Let's Encrypt Wildcard `*.cooperr.de`) erreichbar. Öffentlich geroutet werden ausschließlich der `chaos-controller` und Grafana unter `/grafana` (beide hinter Authelia).
- **Authelia-Portal & Session:**
  - Portal-URL: `https://auth.cooperr.de`
  - Logout-URL (`CHAOSCONTROLLER_LOGOUTURL`): `https://auth.cooperr.de/logout`
  - Session-Cookie-Domain: `cooperr.de`
- **Authelia-Zugriffsregel (geplant für den Produktivstart):**
  - Für `chaosplayground.cooperr.de` erhält `group:profs` eine explizit auf diese Domain begrenzte `policy: one_factor` (Benutzername + starkes Passwort ohne 2FA), während `group:admins` und `group:viewers` auf `policy: two_factor` bleiben (Besitzer-Entscheidung 2026-12-13). Andere Gruppen (`gamers`, `nodes`) und Konten ohne Gruppe bekommen keine Regel und werden durch `default_policy: deny` abgewiesen (Besitzer-Entscheidung 2026-12-18). **Niemals** eine Wildcard-Regel `*.cooperr.de` mit `one_factor` anlegen.
  - Lokal gilt `one_factor` für alle drei Gruppen (Besitzer-Entscheidung 2026-12-18, `docs/local-auth.md`).
  - **Niemals `policy: bypass` konfigurieren:** Nur bei aktiver Authelia-Prüfung ersetzt Traefik eingehende `Remote-User`- und `Remote-Groups`-Header zuverlässig durch die Werte von Authelia.
- **Session-Speicher & Unterschiede zur lokalen Testumgebung (`docs/local-auth.md`):**
  - Das Homelab-Authelia nutzt ebenfalls ein dediziertes, stack-lokales Valkey-Backend (`authelia-valkey`, `valkey/valkey:9.2.2-alpine`, isoliertes `internal: true`-Netz `authelia_session`, ACL-authentifiziert mit AOF+RDB-Persistenz), konfiguriert mit `inactivity: 15m`, `expiration: 1h` und `remember_me: 1M`. Damit überleben aktive Sitzungen Container-Neustarts sowie das nächtliche `04:00`-Backup-Stopp-Fenster von `authelia` (analog zur persistenten Sitzungshaltung in `docs/local-auth.md`).
- **Traefik `serversTransport`:**
  - `traefik-public` (`stacks/traefik-public/pi5/dynamic/20-authelia.yaml`) konfiguriert für den Authelia-Service bereits einen `serversTransport` mit `forwardingTimeouts.idleConnTimeout: 5s`, um unnötige `408`-Timeout-Logeinträge durch Authelias 6-Sekunden-Read-Timeout zu vermeiden (analog zu `local-auth/traefik/dynamic/chaos.yml`).
- **HSTS-Hinweis für lokale Entwicklung (`*.local.cooperr.de`):**
  - `traefik-public` setzt `stsIncludeSubdomains: true` ausschließlich auf Subdomain-Routern (z. B. `auth.cooperr.de`), nicht auf der Apex-Domain `cooperr.de`. Dadurch bleiben Browser-Ausnahmen für das selbst signierte lokale Zertifikat unter `*.local.cooperr.de` weiterhin klickbar.

---

## 2. Gruppen & Rollen (geplante Anpassung im `chaos-controller`)

Im zentralen Verzeichnis (LLDAP) des Homelabs existieren fünf funktionale Benutzergruppen:

- `admins` (Admin-Zugriff auf das gesamte Homelab)
- `profs` (dedizierte Gruppe für den Chaos Playground, ohne VPN-Zugriff, 1FA auf expliziten öffentlichen Apps)
- `gamers` (Minecraft, Mindustry, Dynmap, VPN-Vaultwarden)
- `viewers` (Lesender Zugriff auf Dashboards, kein Admin-Login)
- `nodes` (Externe Beszel-Node-Betreiber + VPN-Vaultwarden)

Eine eigene `chaos-viewer`-Gruppe gibt es im Homelab nicht. Stattdessen gilt für `chaosplayground.cooperr.de`:

| Authelia-Benutzer / Gruppe | Rolle im `chaos-controller` | Berechtigung |
| --- | --- | --- |
| Mitglied von `profs` oder `admins` | `ADMIN` | Dashboard ansehen sowie Chaos, Container und Last steuern |
| Mitglied von `viewers` (ohne `profs` oder `admins`) | `VIEWER` | Nur Dashboard und alle `GET`-Endpunkte ansehen |
| Andere Gruppen (`gamers`, `nodes`) oder ohne Gruppe | keine (`403` von Authelia) | Erreicht den Controller nicht. Käme so ein Benutzer doch durch (z. B. falsche Authelia-Regel), wäre er im Controller `VIEWER`, nie `ADMIN` |
| Nicht angemeldet (`Remote-User` fehlt oder ist leer) | keine (`401`) | Wird bereits durch Traefik/Authelia abgewiesen bzw. vom Controller mit `401` abgelehnt |

### Anpassung im `chaos-controller` (umgesetzt 2026-12-18)

Bereits umgesetzt (`4aeea56`): Standard in `application.yaml` ist `admin-groups: [admins, profs]`, jeder über Authelia authentifizierte Benutzer ohne Admin-Gruppe erhält automatisch die Rolle `VIEWER`. Details: `docs/login.md`.

---

## 3. Traefik- & Docker-Netzwerkvertrag auf dem Pi 5

- **Isoliertes Ingress-Netz:** `traefik-public` läuft mit dem File-Provider (kein Docker-Socket) und teilt ein separates externes Docker-Netz mit `internal: true` (z. B. `public_chaos`) **ausschließlich** mit `chaos-controller` (`:8090`) und `grafana` (`:3000`). Alle übrigen Dienste (`shop-plain`, `shop-resilient`, `inventory-service`, `payment-service`, `load-generator`, `prometheus`, `socket-proxy`) bleiben im internen Projektnetz.
- **Routing-Regeln (analog zu `local-auth/traefik/dynamic/chaos.yml`):**
  - `/actuator` wird von keinem Router erfasst -> `404`.
  - `Host(`chaosplayground.cooperr.de`) && PathPrefix(`/grafana`)` -> Middlewares `security-headers`, `public-ratelimit`, `authelia-forwardauth` -> `http://grafana:3000`.
  - `Host(`chaosplayground.cooperr.de`) && !PathPrefix(`/actuator`) && !PathPrefix(`/grafana`)` -> Middlewares `security-headers`, `public-ratelimit`, `authelia-forwardauth` -> `http://chaos-controller:8090`.
- **`traefik-public`-Integration:** `traefik-public` (`stacks/traefik-public/pi5/dynamic/00-middlewares.yaml` und `60-chaos-playground.yaml`) bindet `public_chaos` ein, definiert `authelia-forwardauth` (`trustForwardHeader: true`, `maxResponseBodySize: 8192`) und leitet `Remote-User`, `Remote-Groups`, `Remote-Name` sowie `Remote-Email` von Authelia an Controller und Grafana weiter (gleichnamige Client-Header werden ersetzt).
- **Grafana `tmpfs` & ausgehender Plugin-Download:**
  - `grafana` startet mit `tmpfs: /var/lib/grafana:exec` und `GF_PLUGINS_PREINSTALL_SYNC: prometheus` und lädt beim Start das Prometheus-Datasource-Plugin aus dem Internet nach.
  - Solange das Plugin nicht fest im Image oder auf einem persistenten Volume liegt, benötigt das interne Compose-Standardnetz des Stacks ausgehenden Internetzugang (`internal: false`). Nur das gemeinsame Proxy-Netz `public_chaos` zu `traefik-public` darf `internal: true` sein.

---

## 4. Komodo-Deployment auf dem Pi 5 (GitOps)

- **Fertige `arm64`-Images nutzen:** Die CI (`.github/workflows/ci.yml`) baut und veröffentlicht bereits alle fünf Anwendungsmodule als `linux/arm64`-Images unter `ghcr.io/cooperr06/<modul>:latest` bzw. `:<sha>` (`shop-service`, `inventory-service`, `payment-service`, `load-generator`, `chaos-controller`). Auf dem Pi 5 soll Komodo direkt diese GHCR-Images ziehen, statt auf dem Pi über `build:` mit Maven zu bauen.
- **Produktions-Compose-Datei (`docker-compose.prod.yml`):** Für Komodo (`[[repo]] chaos-playground`, `[[stack]] chaos-playground-pi5`) live umgesetzt unter Projektname `chaos-playground-pi5`. Bindet `./monitoring/prometheus/prometheus.yml`, `./monitoring/grafana/provisioning` und `./monitoring/grafana/dashboards` direkt aus dem geklonten Repo ein, verzichtet auf `build:` und Host-Ports und verbindet ausschließlich `chaos-controller` und `grafana` mit dem externen `--internal`-Netz `public_chaos`.
  - **Umgebungsvariablen in Komodo:** `DOCKER_GID=992`, `GRAFANA_URL=https://chaosplayground.cooperr.de/grafana`, `GRAFANA_ROOT_URL=https://chaosplayground.cooperr.de/grafana/`, `LOGOUT_URL=https://auth.cooperr.de/logout`, `ADMIN_GROUPS=admins,profs`, `PUBLIC_CHAOS_NETWORK=public_chaos`.
- **Pull-CD & Uptime Kuma (`update-chaos-playground`):**
  - Eine Komodo Action `update-chaos-playground` läuft täglich automatisch als Stage 4 von `nightly-gitops-deploy` (`04:45`) sowie jederzeit manuell per 1-Klick in Komodo. Sie zieht neue Git-Commits/`ghcr.io`-`:latest`-Digests, aktiviert bei Änderungen (oder `FORCE=true`) die Uptime-Kuma-Maintenance (ID `3`), deployt den Stack, wartet auf `(healthy)` von `chaos-controller` und `grafana` und beendet die Maintenance wieder.
- **DNS:** `chaosplayground.cooperr.de` zeigt per öffentlichem `CNAME` auf `cooperr.de`.
- **DNS vor dem Produktivstart:** Im öffentlichen DNS muss `chaosplayground.cooperr.de` als `CNAME` auf `cooperr.de` angelegt werden.
