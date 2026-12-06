# Chaos Playground

Privates Lernprojekt von Colin. Das Repo ist öffentlich lesbar: keine persönlichen Notizen, Namen Dritter, Daten, Arbeitgeberbezüge, Secrets oder Zugangsdaten hier ablegen. Fortschritt und Journal führt Colin außerhalb des Repos.

Sprache mit Colin: Deutsch. Code, Commit-Messages und Bezeichner: Englisch.

## Worum es geht

Ein kleiner Online-Shop aus mehreren Spring-Boot-Diensten, der gezielt sabotiert wird (Ausfall, Latenz, Fehler), um Resilienz-Muster (Circuit Breaker, Retry, Timeout, Fallback) live zu zeigen. Idee, Architektur und Szenarien: `README.md`. Anforderungen pro Baustein: `docs/`.

## Getroffene Entscheidungen

- Ein Git-Repo (Monorepo) mit Maven-Aggregator-POM und einem Modul pro Dienst. Grund: Dienste gehören zusammen, eine gemeinsame `docker-compose.yml`, ein IntelliJ-Projekt mit einem Git-Root.
- Die Root-`pom.xml` hat `spring-boot-starter-parent` als Parent und ist Parent aller Module. Boot-Version, `java.version` und Versions-Overrides stehen nur im Root, nicht in den Modulen.
- Hosting: öffentliches Repo auf GitHub, zusätzlich ein zweites Remote. Pipelines (GitHub Actions) laufen nur auf GitHub. Der Raspberry Pi holt den Code von GitHub.
- Kein Modul `common`, solange es nichts Geteiltes gibt.
- Lokal mit Docker Compose, keine VMs nötig. Mac ist Apple Silicon (arm64). Die Demo läuft später auf einem Raspberry Pi 5 (Komodo, Docker, ebenfalls arm64).
- GroupId `de.cooperr.chaos`, Java 25, Spring Boot 4.1.1, Konfiguration in YAML, ein Maven Wrapper im Root.
- Packages nach Schicht: Unter `de.cooperr.chaos.<dienst>` liegen `controller`, `service`, `client` (Dienste, die andere Dienste per HTTP aufrufen), `dto` (Requests, Responses, Enums), `exception` und `config` (`@ConfigurationProperties`). Die Application-Klasse bleibt im Wurzelpackage, damit der Component-Scan alle Unterpackages findet. Tests liegen im selben Package wie die getestete Klasse, die `*ApplicationTest` im Wurzelpackage. Records in `dto` sind `public`, weil sie von mehreren Packages genutzt werden.
- Ports: shop 8080 (Actuator 9080), inventory 8081, payment 8082, shop-resilient 8083 (Actuator 9083), chaos-controller 8090, load-generator 8091, Prometheus 9090, Grafana 3000. Actuator der Shops läuft auf einem eigenen Port, damit Metriken auch bei vollem Thread-Pool erreichbar bleiben.
- `spring.mvc.problemdetails.enabled: true` in jedem Dienst, damit Fehlermeldungen (RFC 9457) im JSON ankommen.
- `totalAmount` ist der Gesamtbetrag einer Bestellung (im Shop und im `payment-service`). Der Shop hat keine Preisliste, der Aufrufer gibt den Betrag mit.
- Der Shop wird zuerst ohne Resilienz gebaut, Resilience4j kommt mit Szenario 1. `ServiceClient.call` ist dafür die zentrale Stelle. Für Szenario 1 laufen zwei Instanzen desselben Shops nebeneinander (`shop-plain`, `shop-resilient`, Property `shop.resilience-enabled`), der Lastgenerator schickt dieselbe Last an beide.
- Betrieb (geplant): Die Demo läuft unter `chaosplayground.cooperr.de` auf dem Pi, davor Traefik (TLS dort) und Authelia (`https://auth.cooperr.de`). Öffentlich erreichbar (ohne VPN, anders als der Rest des Homelabs) sind nur der `chaos-controller` und Grafana unter `/grafana` (nur lesend, im Controller eingebettet), beide hinter Authelia. Die anderen Dienste bleiben im Docker-Netz. Integrationsvertrag und offene Punkte für Traefik, Authelia und Komodo: `docs/homelab-integration.md`.
- Zugang zum Dashboard (geplant): Anmeldung über Authelia, kein eigenes Login-Formular im Controller. Zwei Rollen über Authelia-Gruppen: Im Homelab-Verzeichnis gibt es `admins`, `profs`, `gamers` und `viewers` — `profs` und `admins` erhalten `admin` (dürfen die Chaos-Knöpfe bedienen), alle anderen über Authelia angemeldeten Benutzer (z. B. `viewers`, `gamers` oder Gäste ohne Gruppe) erhalten automatisch `viewer` (sehen nur das Dashboard; serverseitig im Controller geprüft; geplante Anpassung an `AuthProperties`/`SecurityConfig` siehe `docs/homelab-integration.md`). Zugangsdaten verwaltet Authelia, nicht dieses Repo. Lokal gibt es eine Testumgebung mit Traefik und Authelia, die dem Aufbau auf dem Pi möglichst gleicht. Docker-Zugriff des Controllers nur über den Socket-Proxy `wollomatic/socket-proxy` (arm64 vorhanden), mit Erlaubnisliste nur für die Container von Zahlung und Lager.

## Arbeitsweise

- Colin implementiert selbst. Claude gibt pro Klasse oder Modul die Anforderungen vor (Features, Schnittstellen, Akzeptanzkriterien) und schreibt sie nach `docs/`, Colin setzt um, Claude prüft. Claude schreibt Code erst auf Wunsch.
- Commits direkt auf `main`, keine Issues, Branches oder MRs (Einzelprojekt). Das gilt auch, wenn ein allgemeiner Commit-Skill andere Regeln (Ticket-Keys, Branches) vorgibt.
- Commit-Messages: Englisch, Imperativ im Präsens, ohne Ticket-Key, z. B. "Add circuit breaker for payment calls".
- Commit-Message als eigene Antwort zeigen und auf Colins "ok" warten (keine AskUserQuestion).
- Claude kann in seiner Sandbox nicht pushen (keine Zugangsdaten für die Remotes), das macht Colin mit `git push`. Maven geht offline mit `JAVA_HOME=~/Library/Java/JavaVirtualMachines/temurin-25.0.5/Contents/Home mvn -o verify` (nicht über `./mvnw`, das will `~/.m2/wrapper` anlegen). Claude behauptet nie, ein Build sei grün, ohne ihn gelaufen zu lassen oder Colins Ausgabe gesehen zu haben, und sagt dazu, was geprüft wurde. Ob der Zugriff auf JDK und `~/.m2` so bleibt, hängt von der Sandbox-Konfiguration ab, im Zweifel Colin fragen.
- Tests im Stil der bereits vorhandenen Tests im Projekt schreiben. Klassennamen enden auf `Test` (nicht `Tests`), Klassen und Methoden sind paketprivat (ohne `public`), Methodennamen folgen `methode_zustand_ergebnis` (z. B. `reserve_insufficientStock_returnsConflict`). Ausnahme: `contextLoads`. Strings werden mit `.formatted(...)` zusammengebaut, nicht mit `+` (z. B. `"%s/payments".formatted(BASE_URL)`).
- Spring Boot 4: `@WebMvcTest` liegt in `org.springframework.boot.webmvc.test.autoconfigure`, `@MockBean` gibt es nicht mehr, stattdessen `@MockitoBean` aus `org.springframework.test.context.bean.override.mockito`. Bei Boot-Fragen im Quelltext oder in den Jars unter `~/.m2` nachsehen statt aus dem Gedächtnis zu antworten.
- IntelliJ-Run-Konfigurationen brauchen die VM-Option `-Djava.rmi.server.hostname=localhost`, sonst spammt der JMX-Agent `LocalRMIServerSocketFactory`-Fehler in die Konsole. Die Konfigurationen liegen in `.run/`.
- Keine Secrets, Zugangsdaten oder fremden internen Inhalte in dieses Projekt.
