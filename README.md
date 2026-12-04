# xet-ksef-java-client

Klient Java do komunikacji z **Krajowym Systemem e-Faktur (KSeF 2.0)** dla modułu Odoo
**XET Base** ([`hfb_xmlmap_exporter`](https://github.com/Hadron4biz/hfb_xmlmap_exporter)).

> **Status: w przygotowaniu.** Kod źródłowy i pełna instrukcja zostaną opublikowane
> w tym repozytorium po uporządkowaniu projektu.

## Do czego służy

Moduł XET Base może komunikować się z API KSeF na dwa sposoby (pole **KSeF API Backend**
w konfiguracji providera):

- **Java Client** – pliki JAR z tego projektu, zbudowane na bazie oficjalnego SDK
  Ministerstwa Finansów ([CIRFMF/ksef-client-java](https://github.com/CIRFMF/ksef-client-java)),
  z pełną obsługą podpisu **XAdES**,
- **Python HTTP Client** – klient wbudowany w moduł, bez zależności od Javy.

Backend Java obsługuje podpis XAdES dokumentów w komunikacji z KSeF drugim certyfikatem
(SIGN), zarejestrowanym w KSeF. Podpis XAdES jest dostępny w Javie i .NET, nie w Pythonie.
Obecnie KSeF nie wymaga tego podpisu, ale wymóg może wrócić.

## Współpraca z modułem

| Element | Wartość |
|---|---|
| Java | JDK/JRE 17 dostępna dla użytkownika systemowego Odoo |
| Katalog z plikami JAR | pole **Ścieżka do plików JAR** w providerze, domyślnie `/opt/ksef/client/` |
| Wywołanie | `java -jar <plik>.jar --json-input -out stdout` – dane wejściowe jako JSON na standardowym wejściu, wynik jako JSON na standardowym wyjściu |

| Plik JAR | Operacja w module |
|---|---|
| `ksef-auth.jar` | uwierzytelnienie |
| `ksef-open-session.jar` | otwarcie sesji |
| `ksef-send-invoice.jar` | wysyłka faktury |
| `ksef-close-session.jar` | zamknięcie sesji |
| `ksef-check-status.jar` | status sesji / faktury |
| `ksef-download-upo.jar` | pobranie UPO |
| `ksef-get-received-invoices.jar` | lista i pobieranie faktur zakupowych |

Szczegóły po stronie modułu: [JAVA-CLIENT.md](https://github.com/Hadron4biz/hfb_xmlmap_exporter/blob/20.0/hfb_xmlmap_exporter/JAVA-CLIENT.md).

## Kontakt

Hadron for Business sp. z o.o. · [ksef.odoo.com](https://ksef.odoo.com/) ·
info@hadronforbusiness.com
