# xet-ksef-java-client

Klient Java do komunikacji z **Krajowym Systemem e-Faktur (KSeF 2.0)** dla modułu Odoo
**XET Base** ([`hfb_xmlmap_exporter`](https://github.com/Hadron4biz/hfb_xmlmap_exporter)).

Klient to zestaw plików JAR uruchamianych przez moduł jako osobne procesy. Każdy JAR wykonuje
jedną operację KSeF (uwierzytelnienie, sesja, wysyłka faktury, status, pobieranie faktur zakupowych).
Klient korzysta z oficjalnego SDK Ministerstwa Finansów
([CIRFMF/ksef-client-java](https://github.com/CIRFMF/ksef-client-java)); uwierzytelnia się w KSeF
podpisem **XAdES** certyfikatem AUTH.

> **Gotowe pliki JAR:** [wydanie v2.0.0](https://github.com/Hadron4biz/xet-ksef-java-client/releases/tag/v2.0.0)
> – instalacja bez budowania, zob. [punkt 5](#5-instalacja-na-serwerze-odoo). Budowanie ze źródeł
> (punkty 3–4) jest potrzebne tylko przy zmianach w kodzie.
>
> **Gałąź `2.0`** – wydanie dla KSeF 2.0. Trwają prace nad pełną zgodnością z modułem
> i wzmocnieniem bezpieczeństwa (zob. [Stan projektu](#7-stan-projektu)).

## Spis treści

1. [Kiedy potrzebny jest klient Java](#1-kiedy-potrzebny-jest-klient-java)
2. [Wymagania](#2-wymagania)
3. [Budowanie SDK Ministerstwa Finansów](#3-budowanie-sdk-ministerstwa-finansów)
4. [Budowanie klienta](#4-budowanie-klienta)
5. [Instalacja na serwerze Odoo](#5-instalacja-na-serwerze-odoo)
6. [Współpraca z modułem](#6-współpraca-z-modułem)
7. [Stan projektu](#7-stan-projektu)
8. [Rozwiązywanie problemów](#8-rozwiązywanie-problemów)

---

## 1. Kiedy potrzebny jest klient Java

Moduł XET Base komunikuje się z KSeF na jeden z dwóch sposobów (pole **KSeF API Backend**
w konfiguracji providera):

- **Java Client** – pliki JAR z tego projektu,
- **Python HTTP Client** – klient wbudowany w moduł, bez Javy.

Oba backendy uwierzytelniają się w KSeF tak samo – podpisem XAdES certyfikatem **AUTH**. Klient Java
to druga, niezależna implementacja komunikacji z KSeF, zbudowana na oficjalnym SDK MF: zmiany API
przychodzą z nowymi wersjami SDK, a SDK zawiera też generowanie kodu QR II dla faktur wystawianych
w trybie offline (certyfikat KSeF typu `Offline`; klient i moduł jeszcze tego trybu nie obsługują).

Certyfikat **SIGN** jest obecnie nieużywany: moduł przekazuje go w danych wejściowych, ale żadna
operacja klienta go nie odczytuje. KSeF 2.0 nie przewiduje podpisywania dokumentów drugim certyfikatem.

## 2. Wymagania

| Do czego | Co |
|---|---|
| Budowanie SDK MF | JDK 21 (SDK używa toolchain Java 21, kod wynikowy zgodny z Javą 11) |
| Budowanie klienta | JDK 17 (toolchain Java 17) |
| Uruchamianie (serwer Odoo) | Java 17 lub nowsza dla użytkownika systemowego Odoo |
| Gradle | nie instaluj – oba projekty mają `gradlew`, który pobiera właściwą wersję (8.x). Gradle z pakietów Ubuntu (4.4) jest za stary. |
| Sieć przy budowaniu | dostęp do `github.com`, `services.gradle.org`, `repo1.maven.org` |

Debian / Ubuntu:

	sudo apt install -y openjdk-17-jdk-headless openjdk-21-jdk-headless git

Gradle sam znajduje zainstalowane JDK potrzebne dla danego toolchain.

## 3. Budowanie SDK Ministerstwa Finansów

SDK `pl.akmf.ksef-sdk:ksef-client` jest publikowane tylko w GitHub Packages, które wymagają tokenu
GitHub nawet dla pakietów publicznych. Kod SDK jest publiczny, więc najprościej zbudować je ze
źródeł i zainstalować w lokalnym repozytorium Maven (`~/.m2`) – bez tokenu:

	git clone --depth 1 --branch v3.0.8 https://github.com/CIRFMF/ksef-client-java.git
	cd ksef-client-java
	./gradlew :ksef-client:publishToMavenLocal -x test

Klient szuka SDK najpierw w `~/.m2` (`mavenLocal()` w `build.gradle.kts`). Wersja SDK jest
ustawiona w `build.gradle.kts` (`ksef-client:3.0.8`) – przy zmianie wersji zbuduj SDK z tym samym
tagiem.

Alternatywa: GitHub Packages. W `~/.gradle/gradle.properties` (poza repozytorium):

	gpr.user=<login GitHub>
	gpr.key=<token GitHub z uprawnieniem read:packages>

## 4. Budowanie klienta

	git clone --branch 2.0 https://github.com/Hadron4biz/xet-ksef-java-client.git
	cd xet-ksef-java-client
	./gradlew build

Pliki JAR powstają w `build/libs/`:

| Plik JAR | Zadanie Gradle | Klasa | Operacja w module |
|---|---|---|---|
| `ksef-auth.jar` | `fatJar` | `pl.ksef.auth.Main` | `auth` |
| `ksef-open-session.jar` | `fatJarOpenSession` | `pl.ksef.session.Session` | `open_session` |
| `ksef-send-invoice.jar` | `fatJarSendInvoice` | `pl.ksef.invoice.Invoice` | `send_invoice` |
| `ksef-close-session.jar` | `fatJarCloseSession` | `pl.ksef.session.SessionClose` | `close_session` |
| `ksef-check-status.jar` | `fatJarCheckSessionStatus` | `pl.ksef.session.CheckSessionStatus` | `check_status` |
| `ksef-get-received-invoices.jar` | `fatJarGetReceivedInvoices` | `pl.ksef.invoice.GetReceivedInvoices` | `import_list`, `import_invoice`, `import_invoices` |
| `ksef-auth-legacy.jar` | `fatJarLegacy` | `pl.ksef.auth.MainLegacy` | uwierzytelnienie z pliku YAML (testy ręczne) |

Komunikaty diagnostyczne (standardowe wyjście błędów) nie zawierają tokenów, kluczy ani treści
faktur – moduł zapisuje je w logu komunikacji.

Każdy plik JAR zawiera wszystkie zależności („fat JAR”) i nie wymaga dodatkowych bibliotek.

Pobranie UPO (`download_upo`) i odtworzenie faktury zakupowej (`restore_invoice`) wykonuje sam
moduł (Python) także przy backendzie Java – klient Java nie ma do tego plików JAR.

## 5. Instalacja na serwerze Odoo

### Gotowe pliki JAR (zalecane)

Pliki JAR każdego wydania są na stronie
[Releases](https://github.com/Hadron4biz/xet-ksef-java-client/releases) – do uruchomienia wystarczy
Java 17 lub nowsza (JRE, bez JDK i Gradle):

	sudo apt install -y openjdk-17-jre-headless
	W=https://github.com/Hadron4biz/xet-ksef-java-client/releases/download/v2.0.0
	mkdir ksef-jar && cd ksef-jar
	for f in auth open-session send-invoice close-session check-status get-received-invoices; do
		curl -fLO "$W/ksef-$f.jar"
	done
	curl -fLO "$W/SHA256SUMS"
	sha256sum -c --ignore-missing SHA256SUMS

Każdy plik musi mieć wynik `OK`. Potem zainstaluj je poleceniami poniżej, podając zamiast
`build/libs/ksef-*.jar` pobrane pliki (`ksef-*.jar` w bieżącym katalogu).

`ksef-auth-legacy.jar` (testy ręczne z pliku YAML) nie jest potrzebny do pracy z Odoo.

### Katalog i uprawnienia

Domyślny katalog, w którym moduł szuka plików JAR, to `/opt/ksef/client/` (pole **Ścieżka do
plików JAR** w providerze). Odoo musi mieć prawo odczytu, ale **nie zapisu** – inaczej proces Odoo
(albo każdy, kto przejmie konto `odoo`) mógłby podmienić uruchamiane pliki:

	sudo install -d -o root -g odoo -m 750 /opt/ksef/client
	sudo install -o root -g odoo -m 640 build/libs/ksef-*.jar /opt/ksef/client/

Sprawdzenie:

	sudo -u odoo java -version
	sudo -u odoo ls -l /opt/ksef/client/

Nie ustawiaj uprawnień `777` ani właściciela `odoo` dla tego katalogu.

### Aktualizacja

Pobierz pliki nowego wydania (sprawdź sumy) i zainstaluj je tym samym poleceniem `install` –
nadpisze poprzednie. Restart Odoo nie jest potrzebny: moduł uruchamia plik JAR od nowa przy każdej
operacji. Nie wysyłaj faktur w trakcie podmiany plików.

### Sprawdzenie w Odoo

1. W providerze KSeF ustaw **KSeF API Backend** = **Java Client**, środowisko **testowe**,
   **Ścieżka do plików JAR** = `/opt/ksef/client/`.
2. Wyślij do KSeF testową fakturę.
3. W logu serwera Odoo powinny pojawić się kolejno: `Auth successful`, `Open session success`,
   `Invoice sent`, `close_session completed successfully`, a na fakturze – numer KSeF i UPO.

Błędy uruchomienia Javy (brak pliku, uprawnienia, pamięć) moduł zapisuje w logu komunikacji
i w logu serwera z przyczyną – zob. [punkt 8](#8-rozwiązywanie-problemów).

### Limit pamięci workerów Odoo

Moduł uruchamia Javę z opcjami `-Xmx2g -Xms512m -XX:MaxMetaspaceSize=512m`. Od XET Base **2.25**
proces Java nie dziedziczy limitu pamięci workera Odoo (`limit_memory_hard`) – nic nie trzeba
ustawiać. Obowiązuje tylko twardy limit ustawiony w systemie (np. `LimitAS=` w usłudze systemd,
`ulimit -H -v`): brak albo co najmniej 6 GB.

W XET Base **przed 2.25**, przy pracy z workerami (`workers > 0`), proces Java dziedziczył limit
workera (domyślnie 2,5 GB) i JVM nie startowała. Objaw w logu Odoo:

	[KSeF] Operation failed: Java process error (exit 1): … Could not reserve enough space …

Rozwiązanie: aktualizacja XET Base do 2.25 albo w konfiguracji Odoo `limit_memory_hard = 6442450944`
i `limit_memory_soft = 5368709120`, a potem restart Odoo.

## 6. Współpraca z modułem

Moduł uruchamia każdy plik JAR jako osobny proces:

	java -Xmx2g -Xms512m -XX:MaxMetaspaceSize=512m -XX:+UseSerialGC -jar <plik>.jar [--json-input -out stdout]

- dane wejściowe (konfiguracja, certyfikaty, tokeny, faktura) – JSON na **standardowym wejściu**,
- wynik – JSON na **standardowym wyjściu**,
- komunikaty diagnostyczne – standardowe wyjście błędów,
- `ksef-check-status.jar`: gdy sesja ma odrzucone faktury (`failedInvoiceCount > 0`), wynik zawiera
  `data.failedInvoices` – numer faktury, numer referencyjny, kod i opis statusu (np. 440
  „Duplikat faktury”) oraz szczegóły; `statusDescription` sesji pochodzi z odpowiedzi KSeF,
- argumenty `--json-input -out stdout` moduł dodaje dla wszystkich plików z wyjątkiem
  `ksef-send-invoice.jar`.

Plik konfiguracyjny YAML nie jest potrzebny do pracy z Odoo – służy tylko do ręcznych testów
(`ksef-auth-legacy.jar -c <plik.yml>`). Jeżeli go używasz, trzymaj go poza repozytorium,
z uprawnieniami `600`, bez prawdziwych haseł w historii gita.

Konfiguracja po stronie Odoo (certyfikat AUTH, klucz publiczny MF, backend; SIGN nieużywany) – zob.
[JAVA-CLIENT.md](https://github.com/Hadron4biz/hfb_xmlmap_exporter/blob/20.0/hfb_xmlmap_exporter/JAVA-CLIENT.md)
w repozytorium modułu.

## 7. Stan projektu

Znane rozbieżności i prace w toku:

- Klucz AES sesji i wektor IV są przekazywane między operacjami w kontekście sesji (pole
  `encryptionDebug`), który moduł przechowuje w bazie – do przeglądu w kolejnych wersjach.
- Testy kontraktu (`tests/kontrakt.sh`) sprawdzają obsługę błędnych danych, klucz MF w obu
  postaciach (`open-session`) i `check-status` z atrapą KSeF (`tests/atrapa_ksef.py`, tylko
  127.0.0.1). Pozostałe ścieżki z połączeniem do KSeF – test na środowisku testowym KSeF.

## 8. Rozwiązywanie problemów

| Problem | Rozwiązanie |
|---|---|
| `Could not find pl.akmf.ksef-sdk:ksef-client` | Zbuduj SDK (punkt 3) albo ustaw `gpr.user` / `gpr.key`. |
| `Cannot find a Java installation … languageVersion=21` (SDK) lub `=17` (klient) | Zainstaluj brakujące JDK (punkt 2). |
| `Unsupported class file major version` przy budowaniu | Uruchamiasz Gradle na zbyt nowej Javie – użyj `./gradlew` i JDK 17/21. |
| `JAR file not found` w Odoo | Sprawdź pole **Ścieżka do plików JAR** i nazwy plików (punkt 4). |
| `Permission denied` w Odoo | Katalog `750`, pliki `640`, grupa `odoo` (punkt 5). |
| `Java not found` w Odoo | `sudo -u odoo java -version`. |
| `Java process error (exit 1): … Could not reserve enough space` (starsze wersje modułu: `No error message`) | Za niski `limit_memory_hard` przy workerach (punkt 5). |
| `sha256sum: … FAILED` przy pobieraniu | Plik uszkodzony lub niekompletny – pobierz ponownie; nie instaluj pliku z błędną sumą. |

## Licencja i kontakt

Klient jest udostępniany na licencji **GNU AGPL-3.0** (plik [LICENSE](LICENSE)), tak jak moduł XET Base.
Pliki JAR zawierają biblioteki zewnętrzne na ich własnych licencjach (MIT, LGPL-2.1, Apache-2.0,
BSD), w tym SDK Ministerstwa Finansów na licencji MIT – wykaz w pliku [NOTICE](NOTICE).

Copyright (C) 2025-2026 Hadron for Business sp. z o.o. · [ksef.odoo.com](https://ksef.odoo.com/) · info@hadronforbusiness.com
