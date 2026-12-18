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

Umgesetzt wie unten beschrieben, Standard in `application.yaml` ist `admin-groups: [admins, profs]`, eine Umgebungsvariable ist im Homelab daher nicht nötig. Details: `docs/login.md`.

Stand davor:

Der aktuelle Stand (`AuthProperties` und `SecurityConfig`) unterstützt nur genau **eine** `admin-group` (`String`) sowie **eine** `viewer-group` (`String`), verlangt einen gesetzten `Remote-Groups`-Header (ohne ihn greift der Provider nicht -> `401`) und antwortet bei unbekannten Gruppen mit `403`.

Für die Homelab-Integration sind vor dem Produktiv-Deployment folgende Änderungen im `chaos-controller` nötig:

1. **`AuthProperties` & `application.yaml`:** `chaos-controller.auth.admin-groups` als Liste konfigurierbar machen (`List<String>`, Standard `admins`, `profs` lokal und im Homelab). `viewer-group` entfällt.
2. **`SecurityConfig`:**
   - Sobald `Remote-User` vorhanden und nicht leer ist, erhält der angemeldete Benutzer automatisch mindestens die Rolle `VIEWER`, auch dann, wenn `Remote-Groups` fehlt, leer ist oder nur andere Gruppen enthält (Hinweis: `PreAuthenticatedAuthenticationProvider` ruft `UserDetailsService` bei fehlendem Credentials-Header nicht auf; daher entweder auf ein passendes Filter-/Token-Handling achten oder sicherstellen, dass ein leerer/fehlender Gruppen-Header trotzdem `ROLE_VIEWER` ergibt, solange `Remote-User` gültig gesetzt ist).
   - Enthält `Remote-Groups` (kommagetrennt, getrimmt) mindestens eine Gruppe aus `admin-groups`, erhält der Benutzer zusätzlich `ROLE_ADMIN`.
3. **Tests & CI nachziehen:**
   - `SecurityConfigTest`, `MeControllerTest` und den CI-Smoke-Test (`.github/workflows/ci.yml`) anpassen:
     - Kein `403` mehr auf `GET` für unbekannte oder leere Gruppen (liefert stattdessen `200` als `VIEWER`),
     - weiterhin `401` ohne `Remote-User`,
     - weiterhin `403` bei `POST /services/**` und `POST /load` ohne Admin-Gruppe oder ohne gültiges `X-XSRF-TOKEN`.

---

## 3. Traefik- & Docker-Netzwerkvertrag auf dem Pi 5

- **Isoliertes Ingress-Netz:** `traefik-public` läuft mit dem File-Provider (kein Docker-Socket) und teilt ein separates externes Docker-Netz mit `internal: true` (z. B. `public_chaos`) **ausschließlich** mit `chaos-controller` (`:8090`) und `grafana` (`:3000`). Alle übrigen Dienste (`shop-plain`, `shop-resilient`, `inventory-service`, `payment-service`, `load-generator`, `prometheus`, `socket-proxy`) bleiben im internen Projektnetz.
- **Routing-Regeln (analog zu `local-auth/traefik/dynamic/chaos.yml`):**
  - `/actuator` wird von keinem Router erfasst -> `404`.
  - `Host(`chaosplayground.cooperr.de`) && PathPrefix(`/grafana`)` -> Middlewares `security-headers`, `public-ratelimit`, `authelia-forwardauth` -> `http://grafana:3000`.
  - `Host(`chaosplayground.cooperr.de`) && !PathPrefix(`/actuator`) && !PathPrefix(`/grafana`)` -> Middlewares `security-headers`, `public-ratelimit`, `authelia-forwardauth` -> `http://chaos-controller:8090`.
  - `security-headers` und `public-ratelimit` sind die bestehenden Middlewares aus `00-middlewares.yaml` (wie bei den anderen öffentlichen Routern). `authelia-forwardauth` fehlt dort noch und wird mit der ersten öffentlichen App angelegt (`forwardAuth.address: http://authelia:9091/api/authz/forward-auth`, `authResponseHeaders: [Remote-User, Remote-Groups]`). Die lokale Testumgebung nutzt dieselben Namen und Werte.
  - ForwardAuth übergibt `Remote-User` und `Remote-Groups` von Authelia an den Controller und ersetzt gleichnamige Client-Header.
- **Grafana `tmpfs` & ausgehender Plugin-Download:**
  - `grafana` startet mit `tmpfs: /var/lib/grafana:exec` und `GF_PLUGINS_PREINSTALL_SYNC: prometheus` und lädt beim Start das Prometheus-Datasource-Plugin aus dem Internet nach.
  - Solange das Plugin nicht fest im Image oder auf einem persistenten Volume liegt, benötigt das interne Compose-Standardnetz des Stacks ausgehenden Internetzugang (`internal: false`). Nur das gemeinsame Proxy-Netz `public_chaos` zu `traefik-public` darf `internal: true` sein.

---

## 4. Komodo-Deployment auf dem Pi 5 (GitOps)

- **Fertige `arm64`-Images nutzen:** Die CI (`.github/workflows/ci.yml`) baut und veröffentlicht bereits alle fünf Anwendungsmodule als `linux/arm64`-Images unter `ghcr.io/cooperr06/<modul>:latest` bzw. `:<sha>` (`shop-service`, `inventory-service`, `payment-service`, `load-generator`, `chaos-controller`). Auf dem Pi 5 soll Komodo direkt diese GHCR-Images ziehen, statt auf dem Pi über `build:` mit Maven zu bauen.
- **Produktions-Compose-Datei (`docker-compose.prod.yml`):** Für Komodo eine eigene Compose-Datei im Repo anlegen (damit `./monitoring/prometheus/prometheus.yml` sowie `./monitoring/grafana/provisioning` und `./monitoring/grafana/dashboards` direkt relativ aus dem geklonten Repo eingebunden werden können) mit folgenden Vorgaben:
  1. **Keine Host-Ports:** Alle `127.0.0.1:...`-Portfreigaben entfernen; Zugriff läuft ausschließlich über `public_chaos` und `traefik-public`.
  2. **Externes Netz `public_chaos`:** Nur an `chaos-controller` und `grafana` anbinden.
  3. **`DOCKER_GID` übergeben:** Für `wollomatic/socket-proxy` wird `DOCKER_GID` über die Komodo-Stack-Umgebung auf die Docker-Gruppe des Hosts gesetzt.
  4. **Container-Namen beibehalten:** `chaos-playground-payment` und `chaos-playground-inventory` unverändert lassen, weil `wollomatic/socket-proxy` exakt auf diese Namen filtert.
  5. **Produktive Umgebungsvariablen:**
     - `CHAOSCONTROLLER_GRAFANAURL=https://chaosplayground.cooperr.de/grafana`
     - `CHAOSCONTROLLER_LOGOUTURL=https://auth.cooperr.de/logout`
     - `GF_SERVER_ROOT_URL=https://chaosplayground.cooperr.de/grafana/`
     - `CHAOSCONTROLLER_AUTH_ADMINGROUPS` nur, wenn die Admin-Gruppen von `admins,profs` abweichen (Standard in `application.yaml`)
- **DNS vor dem Produktivstart:** Im öffentlichen DNS muss `chaosplayground.cooperr.de` als `CNAME` auf `cooperr.de` angelegt werden.
