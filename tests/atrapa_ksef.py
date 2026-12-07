"""Atrapa API KSeF dla tests/kontrakt.sh – tylko na 127.0.0.1, bez połączenia z KSeF.

Użycie: python3 tests/atrapa_ksef.py <plik_portu> <plik_zapytań>
Zapisuje numer portu do <plik_portu>, a każde zapytanie (metoda, ścieżka, czy jest nagłówek
Authorization) jako linię do <plik_zapytań>.

Sesje:
  SES-445 – status 445, 1 faktura odrzucona (duplikat, kod 440) – /invoices/failed zwraca ją
  SES-200 – status 200, bez odrzuconych faktur
"""
import json
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer

plik_portu, plik_zapytan = sys.argv[1:3]

ODPOWIEDZI = {
	"/api/v2/sessions/SES-445": {
		"status": {"code": 445, "description": "Błąd weryfikacji, brak poprawnych faktur"},
		"invoiceCount": 1, "successfulInvoiceCount": 0, "failedInvoiceCount": 1,
	},
	"/api/v2/sessions/SES-445/invoices/failed": {
		"invoices": [{
			"ordinalNumber": 1,
			"invoiceNumber": "FV/2026/00004",
			"referenceNumber": "20261204-EE-0000000000-0000000000-00",
			"invoicingDate": "2026-12-04T10:38:16+00:00",
			"status": {"code": 440, "description": "Duplikat faktury",
			           "details": ["Duplikat faktury o numerze KSeF: 0000000000-20261204-000000000000-00"]},
		}],
	},
	"/api/v2/sessions/SES-200": {
		"status": {"code": 200, "description": "Sesja interaktywna przetworzona pomyślnie"},
		"invoiceCount": 1, "successfulInvoiceCount": 1, "failedInvoiceCount": 0,
		"upo": {"pages": [{"referenceNumber": "UPO-1"}]},
	},
}


class Obsluga(BaseHTTPRequestHandler):
	def do_GET(self):
		sciezka = self.path.split("?")[0]
		with open(plik_zapytan, "a", encoding="utf-8") as plik:
			plik.write("GET %s auth=%s\n" % (sciezka, bool(self.headers.get("Authorization"))))
		tresc = ODPOWIEDZI.get(sciezka)
		kod = 200 if tresc is not None else 404
		dane = json.dumps(tresc if tresc is not None else {"error": "not found"}).encode()
		self.send_response(kod)
		self.send_header("Content-Type", "application/json")
		self.send_header("Content-Length", str(len(dane)))
		self.end_headers()
		self.wfile.write(dane)

	def log_message(self, *args):
		pass


serwer = HTTPServer(("127.0.0.1", 0), Obsluga)
with open(plik_portu, "w") as plik:
	plik.write(str(serwer.server_address[1]))
serwer.serve_forever()
