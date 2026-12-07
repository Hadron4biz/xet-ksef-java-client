#!/bin/sh
# Testy kontraktu moduł Odoo (hfb_xmlmap_exporter) <-> pliki JAR klienta.
#
# Moduł uruchamia JAR tak:
#   java -jar <plik>.jar --json-input -out stdout   (ksef-send-invoice.jar – bez argumentów)
# podaje JSON na standardowym wejściu i oczekuje JSON na standardowym wyjściu.
#
# Testy nie łączą się z KSeF – sprawdzają obsługę błędnych danych wejściowych:
#   1. na standardowym wyjściu jest dokładnie jeden obiekt JSON z polem "success": false
#      i niepustym polem "error",
#   2. kod wyjścia 0 (błąd jest opisany w JSON – moduł przy kodzie różnym od 0 nie czyta wyniku),
#   3. JAR nie zapisuje żadnych plików w katalogu tymczasowym (dane wejściowe zawierają tokeny),
#   4. standardowe wyjście błędów nie zawiera wartości tokenu podanego na wejściu.
#
# Użycie:  tests/kontrakt.sh [katalog z plikami JAR]     (domyślnie build/libs)
#          JAVA=/usr/lib/jvm/java-17-openjdk-amd64/bin/java tests/kontrakt.sh

set -u
LIBS=${1:-build/libs}
JAVA=${JAVA:-java}
TOKEN="TEST-TOKEN-NIE-MOZE-WYCIEC-0123456789"
OK=0; BLEDY=0

sprawdz() {  # sprawdz <opis> <jar> <wejście>
	opis=$1; jar=$2; wejscie=$3
	tmp=$(mktemp -d); out=$tmp/out; err=$tmp/err; jtmp=$tmp/javatmp; mkdir "$jtmp"
	if [ "$jar" = ksef-send-invoice ]; then args=""; else args="--json-input -out stdout"; fi
	printf '%s' "$wejscie" | timeout 60 "$JAVA" -Djava.io.tmpdir="$jtmp" -jar "$LIBS/$jar.jar" $args >"$out" 2>"$err"
	rc=$?
	problemy=$(python3 - "$out" "$err" "$jtmp" "$rc" "$TOKEN" <<'EOF'
import json, os, sys
out, err, jtmp, rc, token = sys.argv[1:]
p = []
try:
    wynik = json.loads(open(out, encoding='utf-8').read())
    if not isinstance(wynik, dict): p.append('wynik nie jest obiektem JSON')
    elif wynik.get('success') is not False: p.append('brak "success": false')
    elif not str(wynik.get('error') or '').strip(): p.append('brak opisu błędu w "error"')
except Exception as e:
    p.append('stdout to nie JSON (%s)' % type(e).__name__)
if rc != '0': p.append('kod wyjścia %s' % rc)
pliki = os.listdir(jtmp)
if pliki: p.append('zapisane pliki tymczasowe: %s' % ', '.join(pliki))
tresc_err = open(err, encoding='utf-8', errors='replace').read()
if token in tresc_err: p.append('token w stderr')
if 'SLF4J' in tresc_err: p.append('ostrzeżenie SLF4J w stderr')
print('; '.join(p))
EOF
)
	if [ -z "$problemy" ]; then OK=$((OK+1)); echo "  ok    $jar: $opis"
	else BLEDY=$((BLEDY+1)); echo "  BŁĄD  $jar: $opis – $problemy"; fi
	rm -rf "$tmp"
}

JARY="ksef-auth ksef-open-session ksef-send-invoice ksef-close-session ksef-check-status ksef-get-received-invoices"
for jar in $JARY; do
	[ -f "$LIBS/$jar.jar" ] || { BLEDY=$((BLEDY+1)); echo "  BŁĄD  $jar: brak pliku $LIBS/$jar.jar"; continue; }
	sprawdz "puste wejście" "$jar" ''
	sprawdz "wejście nie jest JSON" "$jar" 'to nie jest JSON'
	sprawdz "pusty obiekt JSON" "$jar" '{}'
	sprawdz "nieznana operacja, token na wejściu" "$jar" \
		"{\"operation\":\"nieznana\",\"config\":{},\"context\":{\"tokens\":{\"accessToken\":\"$TOKEN\"}},\"params\":{}}"
done

# open-session: klucz MF w obu postaciach, jakie może zawierać pole „Klucz publiczny MF (PEM)” –
# PUBLIC KEY (zapisuje go przycisk „Pobierz klucze” w module) i CERTIFICATE (X.509).
# Adres API wskazuje zamknięty port lokalny: oczekiwany jest błąd połączenia (JSON, kod 0),
# a nie błąd wczytania klucza ani „Invalid operation”.
klucz_mf() {  # klucz_mf <public|cert> <katalog> -> PEM jako jedna linia JSON (z \n)
	k=$2/mf.key
	[ -f "$k" ] || openssl genrsa -out "$k" 2048 2>/dev/null
	if [ "$1" = public ]; then openssl rsa -in "$k" -pubout 2>/dev/null
	else openssl req -new -x509 -key "$k" -subj /CN=test-mf -days 1 2>/dev/null; fi | awk '{printf "%s\\n", $0}'
}
sprawdz_open_session() {  # sprawdz_open_session <public|cert>
	rodzaj=$1; d=$(mktemp -d)
	pem=$(klucz_mf "$rodzaj" "$d")
	waznosc=$(date -u -d '+1 hour' +%Y-%m-%dT%H:%M:%SZ)
	wejscie="{\"runtime\":{\"baseUrl\":\"http://127.0.0.1:9/api/v2\",\"integrationMode\":\"test\",\"mfPublicKeyContent\":\"$pem\"},\"context\":{\"nip\":\"0000000000\"},\"tokens\":{\"accessToken\":\"$TOKEN\",\"accessTokenValidUntil\":\"$waznosc\"}}"
	printf '%s' "$wejscie" | timeout 60 "$JAVA" -Djava.io.tmpdir="$d" -jar "$LIBS/ksef-open-session.jar" --json-input -out stdout >"$d/out" 2>"$d/err"
	rc=$?
	problemy=$(python3 - "$d/out" "$d/err" "$rc" "$TOKEN" <<'EOF2'
import json, sys
out, err, rc, token = sys.argv[1:]
p = []
try:
    w = json.loads(open(out, encoding='utf-8').read())
    e = str(w.get('error') or '')
    if w.get('success') is not False: p.append('oczekiwano success=false (brak połączenia)')
    if 'Invalid operation' in e or 'public key' in e.lower() or 'certificate' in e.lower():
        p.append('błąd klucza MF zamiast błędu połączenia: %s' % e[:120])
except Exception as ex:
    p.append('stdout to nie JSON (%s)' % type(ex).__name__)
if rc != '0': p.append('kod wyjścia %s' % rc)
if token in open(err, encoding='utf-8', errors='replace').read(): p.append('token w stderr')
print('; '.join(p))
EOF2
)
	if [ -z "$problemy" ]; then OK=$((OK+1)); echo "  ok    ksef-open-session: klucz MF jako $rodzaj"
	else BLEDY=$((BLEDY+1)); echo "  BŁĄD  ksef-open-session: klucz MF jako $rodzaj – $problemy"; fi
	rm -rf "$d"
}
if [ -f "$LIBS/ksef-open-session.jar" ]; then
	sprawdz_open_session public
	sprawdz_open_session cert
fi

# check-status z atrapą KSeF (tests/atrapa_ksef.py, tylko 127.0.0.1):
#   SES-445 – sesja odrzucona: wynik zawiera listę odrzuconych faktur z kodem i opisem (duplikat),
#   SES-200 – sesja poprawna: bez zapytania o odrzucone faktury.
sprawdz_check_status() {  # sprawdz_check_status <sesja>
	sesja=$1; d=$(mktemp -d)
	python3 "$(dirname "$0")/atrapa_ksef.py" "$d/port" "$d/zapytania" & atrapa=$!
	i=0; while [ ! -s "$d/port" ] && [ $i -lt 50 ]; do sleep 0.1; i=$((i+1)); done
	port=$(cat "$d/port")
	waznosc=$(date -u -d '+1 hour' +%Y-%m-%dT%H:%M:%SZ)
	wejscie="{\"operation\":\"check_status\",\"config\":{\"environment\":\"test\",\"base_url\":\"http://127.0.0.1:$port/api/v2\"},\"context\":{\"tokens\":{\"accessToken\":\"$TOKEN\",\"accessTokenValidUntil\":\"$waznosc\",\"refreshToken\":\"$TOKEN-R\",\"refreshTokenValidUntil\":\"$waznosc\"},\"session\":{\"referenceNumber\":\"$sesja\"}},\"params\":{\"reference_number\":\"$sesja\"}}"
	printf '%s' "$wejscie" | timeout 60 "$JAVA" -Djava.io.tmpdir="$d" -jar "$LIBS/ksef-check-status.jar" --json-input -out stdout >"$d/out" 2>"$d/err"
	rc=$?
	kill $atrapa 2>/dev/null; wait $atrapa 2>/dev/null
	problemy=$(python3 - "$d/out" "$d/err" "$rc" "$TOKEN" "$sesja" "$d/zapytania" <<'EOF2'
import json, sys
out, err, rc, token, sesja, zapytania = sys.argv[1:]
p = []
try:
    w = json.loads(open(out, encoding='utf-8').read())
    dane = w.get('data') or {}
    zap = open(zapytania, encoding='utf-8').read()
    if sesja == 'SES-445':
        f = dane.get('failedInvoices') or []
        if not (len(f) == 1 and f[0].get('invoiceNumber') == 'FV/2026/00004'
                and f[0].get('statusCode') == 440 and f[0].get('statusDescription') == 'Duplikat faktury'
                and f[0].get('statusDetails')):
            p.append('brak odrzuconej faktury w data.failedInvoices: %s' % json.dumps(f, ensure_ascii=False)[:200])
        if dane.get('statusDescription') != 'Błąd weryfikacji, brak poprawnych faktur':
            p.append('statusDescription: %s' % dane.get('statusDescription'))
        if 'GET /api/v2/sessions/SES-445/invoices/failed auth=True' not in zap:
            p.append('brak zapytania o odrzucone faktury z tokenem')
    else:
        if dane.get('failedInvoices'):
            p.append('failedInvoices przy sesji bez odrzuceń')
        if '/invoices/failed' in zap:
            p.append('zbędne zapytanie o odrzucone faktury')
        if w.get('success') is not True or dane.get('upoAvailable') is not True:
            p.append('oczekiwano success=true i upoAvailable=true')
except Exception as ex:
    p.append('stdout to nie JSON / brak danych (%s: %s)' % (type(ex).__name__, ex))
if rc != '0': p.append('kod wyjścia %s' % rc)
if token in open(err, encoding='utf-8', errors='replace').read(): p.append('token w stderr')
print('; '.join(p))
EOF2
)
	if [ -z "$problemy" ]; then OK=$((OK+1)); echo "  ok    ksef-check-status: atrapa KSeF, sesja $sesja"
	else BLEDY=$((BLEDY+1)); echo "  BŁĄD  ksef-check-status: atrapa KSeF, sesja $sesja – $problemy"; fi
	rm -rf "$d"
}
if [ -f "$LIBS/ksef-check-status.jar" ]; then
	sprawdz_check_status SES-445
	sprawdz_check_status SES-200
fi

# Adresy KSeF w źródłach: tylko *.ksef.mf.gov.pl. Adres domyślny używany, gdy wejście nie podaje
# baseUrl; przestrzeń nazw AuthTokenRequest musi być http://ksef.mf.gov.pl/auth/token/2.0.
if [ -d src/main ]; then
	zle=$(grep -rn "localhost" src/main || true)
	if [ -z "$zle" ]; then OK=$((OK+1)); echo "  ok    źródła: adresy KSeF bez localhost"
	else BLEDY=$((BLEDY+1)); echo "  BŁĄD  źródła: adresy localhost zamiast ksef.mf.gov.pl:"; echo "$zle" | sed 's/^/          /'; fi
fi

echo "Wynik: $OK ok, $BLEDY błędów"
[ "$BLEDY" -eq 0 ]
