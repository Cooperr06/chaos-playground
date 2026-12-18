# Aufgabe: Szenario 2, Lager fällt aus

Der Container des `inventory-service` wird über den `chaos-controller` gestoppt oder pausiert. Beide Shops bekommen weiter dieselbe Last:

- `shop-plain` ohne Schutz: Jede Bestellung scheitert mit `502`, im schlimmsten Fall erst nach langer Zeit. Im ersten CI-Lauf hing eine Bestellung während des Stopps 2 Minuten 18 Sekunden (`docs/chaos-controller.md`, "Beobachtung für Szenario 2"), weil der `InventoryClient` keinen Timeout hat.
- `shop-resilient` mit Timeout, Retry, Circuit Breaker und Fallback: Kurze Aussetzer fängt der Retry ab, die Bestellung klappt im zweiten oder dritten Versuch. Bei einem längeren Ausfall öffnet der Breaker, der Shop ruft das Lager nicht mehr auf und antwortet sofort mit dem Fallback "Verfügbarkeit wird geprüft". Nach dem Neustart des Lagers schließt der Breaker wieder, ohne dass jemand eingreift.

Im Dashboard sieht man beim Shop mit Schutz: Die Antwortzeit steigt kurz (Wiederholungen mit Wartezeit), fällt dann, sobald der Breaker offen ist, und die Ergebnisse wechseln von `201` zu `202`.

## Features

1. **Timeouts** (nur mit Resilienz) im `InventoryClient`, zwei neue Felder im `ShopProperties`-Record:
   - `shop.inventory-connect-timeout` (Standard `500ms`): Verbindungsaufbau. Am `HttpClient` des JDK über `HttpClient.newBuilder().connectTimeout(...)`, der dann an `new JdkClientHttpRequestFactory(HttpClient)` geht (Konstruktor in `spring-web` 7.0.9 vorhanden).
   - `shop.inventory-timeout` (Standard `1s`): Warten auf die Antwort, über `setReadTimeout(Duration)` an der Factory, wie beim `PaymentClient`.
   - Ohne Resilienz bleibt der `InventoryClient` wie bisher.
2. **Retry** (nur mit Resilienz) um die Aufrufe des Lagers, Name `inventory-service`. Konfiguration in der `application.yaml`:
   ```
   resilience4j:
     retry:
       instances:
         inventory-service:
           max-attempts: 3
           wait-duration: 200ms
           enable-exponential-backoff: true
           exponential-backoff-multiplier: 2
           retry-exceptions:
             - de.cooperr.chaos.shop.exception.DownstreamServiceException
   ```
   - `max-attempts` zählt den ersten Aufruf mit: 3 heißt ein Aufruf und höchstens zwei Wiederholungen (`RetryImpl` in `resilience4j-retry` 2.4.0 bricht bei `attempt >= maxAttempts` ab). Wartezeiten 200 ms, dann 400 ms.
   - `retry-exceptions`: Wiederholt wird nur, was `ServiceClient` als technischen Fehler übersetzt (Verbindungsfehler, Timeout, Fehlerstatus, leere Antwort). Nicht wiederholt werden `ProductNotFoundException` (fachlich, ein zweiter Versuch ändert nichts) und `CallNotPermittedException` (Breaker offen, sonst würde der Retry gegen den offenen Breaker anrennen).
   - Die Bedeutung jedes Werts bitte in der Resilience4j-Doku nachlesen (Retry, Abschnitt "Create and configure Retry") und im Code kurz kommentieren, warum er so gewählt ist.
3. **Circuit Breaker** (nur mit Resilienz) um die Aufrufe des Lagers, Name `inventory-service`, dieselben Werte wie beim Breaker der Zahlung (`docs/scenario-1.md`, Punkt 4). Zusätzlich:
   ```
           ignore-exceptions:
             - de.cooperr.chaos.shop.exception.ProductNotFoundException
   ```
   Sonst zählt jede Bestellung für ein unbekanntes Produkt als Fehlschlag, und genug `404`s öffnen den Breaker, obwohl das Lager läuft.
4. **Reihenfolge: Retry außen, Breaker innen.** Jeder einzelne Versuch zählt im Breaker. Ist der Breaker offen, scheitert schon der erste Versuch mit `CallNotPermittedException`, und der Retry wiederholt nicht (Punkt 2). Damit kostet eine Bestellung bei offenem Breaker keine Wartezeit mehr.
5. **Fallback** (nur mit Resilienz): Scheitert das Reservieren (auch nach den Wiederholungen, oder Breaker offen), antwortet der Shop mit `202 Accepted` und dem neuen Status `AVAILABILITY_PENDING` ("Verfügbarkeit wird geprüft"). `reservationId` und `paymentId` sind `null`, die Zahlung wird gar nicht erst aufgerufen: Ohne Reservierung zu bezahlen wäre falsch.
   - `404` für ein unbekanntes Produkt bleibt `404`, auch mit Resilienz.
   - Ohne Resilienz bleibt es bei `502`.
   - Wie bei `PAYMENT_PENDING`: Das Nachprüfen gibt es nicht wirklich, der Status ist nur die Antwort an die Kundschaft.
6. **Actuator:** `retries` in `management.endpoints.web.exposure.include` ergänzen. `GET /actuator/retries` listet die Retry-Instanzen, `/actuator/circuitbreakers` zeigt jetzt zwei Breaker.
7. **Logging:** Zustandswechsel des neuen Breakers auf INFO wie beim Breaker der Zahlung. Jede Wiederholung auf DEBUG (`retry.getEventPublisher().onRetry(...)`, mit Versuchsnummer und Wartezeit). Pro Fallback eine Zeile auf DEBUG, wie bei `PAYMENT_PENDING`.

## Vorgaben zur Umsetzung

- **Keine neue Abhängigkeit.** `resilience4j-retry` 2.4.0 kommt schon über `resilience4j-spring-boot4`, die Auto-Configuration legt eine `RetryRegistry` an (bitte beim Umsetzen prüfen, dass die Instanz aus der YAML dort ankommt, wie bei der `CircuitBreakerRegistry` in Szenario 1).
- **Programmatisch, keine Annotationen**, aus demselben Grund wie in Szenario 1 (AspectJ fehlt, nicht per Property abschaltbar).
- **`ServiceClient.call` bleibt die zentrale Stelle.** `ServiceClient` bekommt zusätzlich einen optionalen `Retry`. Die Reihenfolge aus Punkt 4 steht nur dort: Retry um den Breaker, Breaker um `execute`. Ohne Retry und ohne Breaker verhält sich `call` wie bisher, der `PaymentClient` bekommt keinen Retry (das ist Szenario 3).
- **Fallback im `OrderService`**, wie in Szenario 1: Er fängt die `DownstreamServiceException` des Lagers und entscheidet anhand von `resilience-enabled`. `ProductNotFoundException` ist keine `DownstreamServiceException` und läuft unverändert durch.
- `OrderStatus` bekommt `AVAILABILITY_PENDING`. Der `OrderController` antwortet bei jedem `*_PENDING` mit `202`.
- **Bekannte Grenze, nicht lösen:** Ein wiederholter `POST` auf die Reservierung kann doppelt reservieren, wenn der erste Aufruf im Lager angekommen ist und nur die Antwort fehlt (Read-Timeout, pausierter Container). Das Lager hat keinen Bestand, eine doppelte Reservierung schadet hier nicht. Die übliche Lösung wäre ein Idempotenzschlüssel pro Bestellung, den das Lager wiedererkennt. Im Code an der Retry-Konfiguration kurz kommentieren.

## Beim Umsetzen prüfen und hier nachtragen

Nicht geprüft, nur erwartet:

- **Gestoppter Container:** Der Name `inventory-service` löst im Docker-Netz nicht mehr auf, oder die Verbindung wird abgelehnt. Der Fehler sollte sofort kommen, ohne Timeout.
- **Pausierter Container:** Der Verbindungsaufbau klappt, die Antwort bleibt aus. Hier sollte erst der Read-Timeout (1 s) greifen.
- **Nach dem Neustart:** In der CI schlug die erste Bestellung nach dem Neustart fehl (`docs/chaos-controller.md`). Mit Retry sollte sie im zweiten Versuch klappen. Was genau dort schiefgeht, steht noch aus.

## Umsetzung (Stand 2026-12-18)

Umgesetzt und mit `mvn -o verify` im Root geprüft (alle 6 Module grün, im `shop-service` 35 Tests): Features 1 bis 7, Tests aus den Akzeptanzkriterien, Dashboard (JSON per Skript erzeugt, nicht in Grafana angesehen), CI-Schritt (YAML geparst, nicht in der CI gelaufen).

- Die `RetryRegistry` übernimmt die Instanz `inventory-service` aus der YAML (`ShopServiceApplicationResilientTest`), ebenso die `CircuitBreakerRegistry`.
- Der Name der Retry-Metrik `resilience4j_retry_calls_total` und die Werte von `kind` stammen aus `AbstractRetryMetrics` (`resilience4j-micrometer` 2.4.0, `FunctionCounter`), nicht aus `/actuator/prometheus`.
- Das Log "Order failed" (und "Availability pending") nennt jetzt die Ursache (`cause`), wie in `docs/chaos-controller.md` gefordert.
- Manuelle Demo am 2026-12-18 (10 Bestellungen pro Sekunde, Lager einmal pausiert und einmal gestoppt, jeweils etwa 30 Sekunden, mit dem lokalen Auth-Stack):
  - `shop-plain`: Beim Pausieren viele `timeout`, beim Stoppen viele `502`. Die Antwortzeit stieg stark, die belegten Threads bis auf 20.
  - `shop-resilient`: Viele `202`. Der Breaker des Lagers öffnete etwa 8 Sekunden nach dem Pausieren, die Antwortzeit stieg kurz und fiel wieder, solange er offen war. Beim Stoppen öffnete er ebenfalls.
  - `/actuator/circuitbreakers` auf 9083: `inventory-service` `OPEN` beim Pausieren und beim Stoppen, nach dem Fortsetzen und nach dem Starten wieder `CLOSED`, ohne Eingriff. `payment-service` blieb immer `CLOSED`.
  - Im Panel "Retries beim Lager" gehen bei offenem Breaker "ohne Retry geklappt" zurück und "gescheitert, nicht wiederholt" steigt: Bei offenem Breaker scheitert schon der erste Versuch mit `CallNotPermittedException`, die der Retry nicht wiederholt (`failed_without_retry` zählt jeden Fehler, der nicht zu `retry-exceptions` gehört, `RetryImpl` in `resilience4j-retry` 2.4.0).
- Der Retry wird bei 10 Bestellungen pro Sekunde vom Breaker überholt: Nach der Demo stand `resilience4j_retry_calls_total` (aus `/actuator/prometheus`) bei `failed_with_retry` 0 und `successful_with_retry` 0, `failed_without_retry` 1089, `successful_without_retry` 6152. Erklärung (gerechnet, nicht gemessen): Der Breaker öffnet nach 5 Fehlversuchen aller Bestellungen zusammen, bevor eine einzelne Bestellung 3 Fehlversuche gesammelt hat. Ihr nächster Versuch wird abgewiesen und zählt als `failed_without_retry`. Einen kurzen Aussetzer, den der Retry abfängt, zeigt man deshalb bei niedriger Last: Last auf 1 pro Sekunde, Lager 2 bis 3 Sekunden pausieren, erwartet ist `successful_with_retry` größer als 0 (noch nicht ausprobiert). Dass der Retry greift, belegen die Tests in `InventoryClientTest`.
- Offen: Ob der Fehler beim gestoppten Container sofort oder erst nach einem Timeout kam, ob beim pausierten Container der Read-Timeout greift und ob die erste Bestellung nach dem Neustart klappt. Nicht beobachtet.

## Dashboard

- Die beiden bestehenden Panels "Aufrufe der Zahlung, mit Schutz" und "Circuit Breaker, mit Schutz" filtern nur auf `job="shop-resilient"`. Mit einem zweiten Breaker im selben Shop würden sie Zahlung und Lager vermischen. Alle Abfragen dort bekommen `name="payment-service"`.
- Zwei neue Panels für das Lager, nach demselben Muster mit `name="inventory-service"`: Aufrufe des Lagers (erfolgreich, fehlgeschlagen, abgewiesen) und Zustand des Breakers.
- Ein neues Panel "Retries beim Lager": `sum by (kind) (rate(resilience4j_retry_calls_total{job="shop-resilient",name="inventory-service"}[$__rate_interval]))`. Die Werte von `kind` sind `successful_without_retry`, `successful_with_retry`, `failed_without_retry` und `failed_with_retry` (`AbstractRetryMetrics` in `resilience4j-micrometer` 2.4.0). Den Namen `resilience4j_retry_calls_total` bitte in `/actuator/prometheus` nachsehen, bevor das Panel gebaut wird.

## Docker Compose, Lastgenerator und CI

- Docker Compose und Lastgenerator: unverändert.
- CI, Job `smoke-test`, im Schritt "Chaos controller stops and starts inventory": Während das Lager gestoppt ist, eine Bestellung an `shop-resilient` (Port 8083) mit `--max-time 10`, erwartet `202`. Keine Bestellung an `shop-plain` in dieser Zeit, sie kann ohne Timeout minutenlang hängen.
- Im selben Schritt nach dem Neustart: Die bestehende Schleife, die auf `201` von `shop-plain` wartet, bleibt. Zusätzlich dieselbe Schleife für `shop-resilient`. Der Breaker kann nach dem Neustart noch bis zu 10 Sekunden offen sein, die Schleife hat genug Versuche (10 mal 2 Sekunden).

## Tests (Akzeptanzkriterien)

- `InventoryClientTest`, zusätzlich mit Retry und Breaker, beide direkt im Test erzeugt (`Retry.of(...)`, `CircuitBreaker.of(...)`), kein Spring, kleine Werte (Wartezeit 1 ms):
  - Erster Aufruf `withServerError()`, zweiter erfolgreich: `reserve` liefert die Reservierung, der Mock-Server bekam genau zwei Aufrufe.
  - Drei Fehler hintereinander: `DownstreamServiceException`, genau drei Aufrufe.
  - `404`: `ProductNotFoundException`, genau ein Aufruf (kein Retry), der Breaker zählt keinen Fehlschlag (`getMetrics().getNumberOfFailedCalls()` ist 0).
  - Breaker offen (`transitionToOpenState()`): `DownstreamServiceException`, kein Aufruf am Mock-Server.
  - Ohne Retry und Breaker: bestehende Tests bleiben unverändert grün.
- `OrderServiceTest`:
  - Mit Resilienz und scheiterndem Lager: Status `AVAILABILITY_PENDING`, `reservationId` und `paymentId` `null`, die Zahlung wird nicht aufgerufen (`verifyNoInteractions(paymentClient)`).
  - Ohne Resilienz und scheiterndem Lager: `DownstreamServiceException` wie bisher.
  - Mit Resilienz und unbekanntem Produkt: `ProductNotFoundException`, kein Fallback.
- `OrderControllerTest`: `AVAILABILITY_PENDING` vom Service ergibt `202`.
- `contextLoads` mit und ohne Resilienz läuft weiter (beide Klassen gibt es schon).
- `mvn -o verify` im Root ist grün, der Smoke-Test in der CI auch.

## Manuell prüfen (die eigentliche Demo)

Mit `docker compose up --build -d`, angemeldet über die Oberfläche oder mit Headern direkt am Controller (`docs/login.md`, "Manuell prüfen"):

1. Last auf 10 pro Sekunde.
2. Lager im Dashboard pausieren, 30 Sekunden warten, fortsetzen.
3. Lager stoppen, 30 Sekunden warten, starten.

Erwartet, das ist die Demo:

- `shop-plain`: Beim Pausieren und beim Stopp steigen offene Anfragen und belegte Threads, Ergebnisse `502` oder `timeout`.
- `shop-resilient`: Erst einige Bestellungen mit Wiederholungen, dann öffnet der Breaker des Lagers, die Ergebnisse sind `202` mit wenigen Millisekunden Antwortzeit. Nach dem Fortsetzen oder Neustart nach höchstens etwa 10 Sekunden `HALF_OPEN`, dann `CLOSED`, wieder `201`.
- `GET localhost:9083/actuator/circuitbreakers`: zwei Breaker, `inventory-service` während des Ausfalls `OPEN`, `payment-service` bleibt `CLOSED`.
- Unterschied Pausieren und Stoppen festhalten (siehe "Beim Umsetzen prüfen").

## Nicht Teil dieser Aufgabe

- Retry bei der Zahlung (Szenario 3)
- Idempotenzschlüssel für Reservierungen
- Reservierungen wirklich nachprüfen oder freigeben
- Timeouts oder Retry für `shop-plain`
- Zweite Lager-Instanz (Szenario 4)
