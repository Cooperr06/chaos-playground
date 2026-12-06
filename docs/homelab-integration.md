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
  - Für `chaosplayground.cooperr.de` gilt `policy: one_factor` (Benutzername + Passwort ohne 2FA, passend für Profs und Gäste) für alle gültigen Benutzerkonten.
  - **Niemals `policy: bypass` konfigurieren:** Nur bei aktiver Authelia-Prüfung ersetzt Traefik eingehende `Remote-User`- und `Remote-Groups`-Header zuverlässig durch die Werte von Authelia.
- **Unterschied zur lokalen Testumgebung (`docs/local-auth.md`):**
  - Das Homelab-Authelia hält Sitzungen aktuell im Arbeitsspeicher (kein Redis), mit `inactivity: 15m`, `expiration: 1h` und `remember_me: -1`.
- **Traefik `serversTransport`:**
  - Auch `traefik-public` braucht für den Authelia-Service einen `serversTransport` mit `forwardingTimeouts.idleConnTimeout: 5s`, um unnötige `408`-Timeout-Logeinträge durch Authelias 6-Sekunden-Read-Timeout zu vermeiden (analog zu `local-auth/traefik/dynamic/chaos.yml`).
- **HSTS-Hinweis für lokale Entwicklung (`*.local.cooperr.de`):**
  - `traefik-public` setzt `stsIncludeSubdomains: true` ausschließlich auf Subdomain-Routern (z. B. `auth.cooperr.de`), nicht auf der Apex-Domain `cooperr.de`. Dadurch bleiben Browser-Ausnahmen für das selbst signierte lokale Zertifikat unter `*.local.cooperr.de` weiterhin klickbar.

---

## 2. Gruppen & Rollen (geplante Anpassung im `chaos-controller`)

Im zentralen Verzeichnis (LLDAP) des Homelabs existieren genau vier Benutzergruppen:

- `admins` (Admin-Zugriff auf das gesamte Homelab)
- `profs` (dedizierte Gruppe für den Chaos Playground)
- `gamers`
- `viewers` (Lesender Zugriff auf Dashboards, kein Admin-Login)

Eine eigene `chaos-viewer`-Gruppe gibt es im Homelab nicht. Stattdessen gilt für `chaosplayground.cooperr.de`:

| Authelia-Benutzer / Gruppe | Rolle im `chaos-controller` | Berechtigung |
| --- | --- | --- |
| Mitglied von `profs` oder `admins` | `ADMIN` | Dashboard ansehen sowie Chaos, Container und Last steuern |
| Alle anderen über Authelia angemeldeten Benutzer (z. B. `viewers`, `gamers` oder Gastkonten ohne Gruppenzuordnung) | `VIEWER` | Nur Dashboard und alle `GET`-Endpunkte ansehen |
| Nicht angemeldet (`Remote-User` fehlt oder ist leer) | — (`401`) | Wird bereits durch Traefik/Authelia abgewiesen bzw. vom Controller mit `401` abgelehnt |

### Offene Anpassung im `chaos-controller`

Der aktuelle Stand (`AuthProperties` und `SecurityConfig`) unterstützt nur genau **eine** `admin-group` (`String`) sowie **eine** `viewer-group` (`String`), verlangt einen gesetzten `Remote-Groups`-Header (ohne ihn greift der Provider nicht -> `401`) und antwortet bei unbekannten Gruppen mit `403`.

Für die Homelab-Integration sind vor dem Produktiv-Deployment folgende Änderungen im `chaos-controller` nötig:

1. **`AuthProperties` & `application.yaml`:** `chaos-controller.auth.admin-groups` als Liste konfigurierbar machen (z. B. `List<String>`, Standard lokal `chaos-admin`; im Homelab per Umgebungsvariable auf `admins,profs` gesetzt). `viewer-group` entfällt.
2. **`SecurityConfig`:**
   - Sobald `Remote-User` vorhanden und nicht leer ist, erhält der angemeldete Benutzer automatisch mindestens die Rolle `VIEWER` — auch dann, wenn `Remote-Groups` fehlt, leer ist oder nur andere Gruppen enthält (Hinweis: `PreAuthenticatedAuthenticationProvider` ruft `UserDetailsService` bei fehlendem Credentials-Header nicht auf; daher entweder auf ein passendes Filter-/Token-Handling achten oder sicherstellen, dass ein leerer/fehlender Gruppen-Header trotzdem `ROLE_VIEWER` ergibt, solange `Remote-User` gültig gesetzt ist).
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
  - `Host(`chaosplayground.cooperr.de`) && PathPrefix(`/grafana`)` -> Middleware `authelia-forwardauth` -> `http://grafana:3000`.
  - `Host(`chaosplayground.cooperr.de`) && !PathPrefix(`/actuator`) && !PathPrefix(`/grafana`)` -> Middleware `authelia-forwardauth` -> `http://chaos-controller:8090`.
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
     - `CHAOSCONTROLLER_AUTH_ADMINGROUPS=admins,profs` (nach Umsetzung der Rollenanpassung in Abschnitt 2)
- **DNS vor dem Produktivstart:** Im öffentlichen DNS muss `chaosplayground.cooperr.de` als `CNAME` auf `cooperr.de` angelegt werden.
