# BERGFORM – private Android-Radtrainings-App

BERGFORM ist auf das persönliche Radtraining und den 1,9-km-Zielanstieg (168 Höhenmeter, rechnerisch rund 8,8 % Steigung) ausgerichtet. Die App hat kein Benutzerkonto, keinen Server und keine Hintergrund-Synchronisierung. Import und Auswertung laufen lokal auf dem Android-Gerät.

## Funktionen

- Startseite mit Zielanstieg; Trainingssummen und letzte Fahrt berücksichtigen nur Touren ohne Motorunterstützung (unterstützte Fahrten bleiben in der vollständigen Fahrtenliste)
- Progressiver 8-Wochen-Radtrainingsplan mit drei bis vier Einheiten pro Woche: Montag/Freitag am Ergometer, Mittwoch/Sonntag draußen; Dienstag, Donnerstag und Samstag sind Ruhetage
- Intervalltimer mit eigenständigen Aufwärm-, Belastungs-, Erholungs- und Ausrollphasen; die letzte Belastung erhält keine unnötige zusätzliche Erholung
- Dokumentation des Zielanstiegs mit Fahrzeit, Stopps und Kennzeichnung der Motorunterstützung
- FIT-Import mit Garmin FIT SDK: GPS, Zeitreihe, Geschwindigkeit, Leistung, Trittfrequenz, Puls und Höhenwerte – jeweils nur, wenn in der Datei vorhanden; fehlende Höhenmeter können aus Höhenmesspunkten vorsichtig geschätzt und als Schätzung markiert werden
- GPX-Import: GPS-Strecke, Zeitstempel, aus GPS berechnete (als Schätzung markierte) Distanz und grob geschätzte Höhenmeter; getrennte Tracksegmente bleiben getrennt, fehlende Zeitstempel werden als unbekannt ausgewiesen; GPX enthält normalerweise keine Watt-, Puls- oder Trittfrequenzdaten
- Samsung-Health-Import über Health Connect: nur von Samsung Health stammende Radtouren der letzten 30 Tage werden als Auswahl angezeigt; andere Health-Connect-Quellen werden nicht als Samsung-Health-Fahrten ausgegeben; falls Distanz oder Höhenmeter fehlen, können sie aus einer freigegebenen GPS-Route geschätzt und in der Detailansicht entsprechend markiert werden
- Zunächst wird nur die Berechtigung zum Anzeigen der Radtouren angefragt; optionale Messwert-Berechtigungen erst, nachdem du eine konkrete Tour angetippt hast
- GPS-Route aus Health Connect wird ebenfalls erst für die ausgewählte Tour separat angefragt
- Kennzeichnung „mit Motor“ / „ohne Motor“ pro importierter Fahrt; nachträgliche Korrektur direkt in den Fahrtdetails
- Zusammenführung mutmaßlich identischer Fahrten aus mehreren Quellen und Schutz gegen doppelten Import derselben Quelle
- Fahrtdetails mit Diagrammen, GPS-Spur-Vorschau und Löschmöglichkeit
- Hell-, Dunkel- und Systemdarstellung
- Lokale Datenspeicherung: jede Fahrt wird separat im privaten App-Speicher abgelegt

## Bosch eBike Flow

BERGFORM greift nicht direkt auf dein Bosch-Konto zu. Exportiere eine Fahrt in Bosch eBike Flow als FIT-Datei und wähle sie in BERGFORM über **FIT / GPX** aus. FIT ist vorzuziehen, weil es zusätzlich zur Route auch Leistungs-, Trittfrequenz- und weitere Messwerte enthalten kann. Eine GPX-Datei ist der Fallback, wenn nur die Route zur Verfügung steht.

## Samsung Health / Health Connect

Samsung Health muss die Daten an Health Connect weitergeben. Wenn du **Samsung Health** antippst, fragt BERGFORM zunächst nur die Leseberechtigung für Trainingseinheiten an und lädt die Liste der von Samsung Health stammenden Radtouren der letzten 30 Tage. Das allein importiert noch keine Fahrt. Erst nachdem du eine konkrete Tour antippst, werden optionale Berechtigungen für Messwerte angefragt und deren Werte gelesen; die GPS-Route wird anschließend mit dem gesonderten Health-Connect-Routendialog angefragt.

Welche Messwerte wirklich ankommen, hängt davon ab, was Samsung Health für die jeweilige Aktivität an Health Connect übergibt und welche Leseberechtigungen du erteilst. Fehlende Daten werden als nicht vorhanden angezeigt und nicht künstlich ergänzt.

## Datenschutz und Speicher

- Keine INTERNET-Berechtigung, kein Analytics-SDK, kein Konto und kein Server.
- Keine Hintergrundjobs und keine automatische Synchronisierung.
- Eine Samsung-Health-Aktivität wird niemals ohne deine Auswahl importiert.
- FIT-/GPX-Dateien werden nur im Moment der Auswahl gelesen; der Inhalt wird anschließend lokal in BERGFORM gespeichert.
- Fahrten liegen in separaten JSON-Dateien im privaten App-Speicher. Einstellungen werden lokal mit DataStore gespeichert.
- Beim Deinstallieren der App werden ihre lokalen Daten normalerweise mit entfernt.

## Projekt bauen

### GitHub Actions

1. ZIP entpacken.
2. Den vollständigen Inhalt des Ordners `BERGFORM` in ein neues GitHub-Repository laden – einschließlich des versteckten Ordners `.github`.
3. Den Upload in `main` oder `master` übernehmen.
4. **Actions → BERGFORM Android APK** öffnen.
5. Nach erfolgreichem Lauf das Artefakt **BERGFORM-debug-apk** herunterladen und entpacken.
6. `app-debug.apk` auf das Android-Handy übertragen und installieren. Gegebenenfalls muss Android die Installation aus dieser Quelle erlauben.

Der Workflow führt `clean`, die Unit-Test-Task, Android Lint und `assembleDebug` aus. Bei einem Fehler zeigt der Actions-Lauf die konkrete Build-Meldung.

### Lokal mit Android Studio

- Java 17
- Android SDK Platform 35
- Gradle 8.9
- Android Gradle Plugin 8.7.2
- Kotlin 2.1.21

Das Projekt verwendet Jetpack Compose, Material 3, DataStore, Garmin FIT SDK 21.223.0 und Health Connect 1.1.0 (stabile Version).

## Bekannte Grenzen vor dem ersten Gerätetest

- Der Bosch-eBike-Flow-Cloudzugriff ist nicht integriert; die Übernahme erfolgt über exportierte FIT-/GPX-Dateien.
- Health Connect zeigt nur die jüngsten 30 Tage an. Ältere Aufzeichnungen können zusätzliche Android-Berechtigungen erfordern und sind aktuell nicht Teil der Auswahl.
- GPX-Distanz und Höhenmeter sind Näherungen aus den GPS-/Höhenpunkten der Datei; GPS-Höhen können ungenau sein. Auch bei Samsung Health können Distanz/Höhenmeter ersatzweise aus einer freigegebenen Route berechnet werden; solche Werte sind in den Fahrtdetails als geschätzt gekennzeichnet.
- Die GPS-Vorschau ist eine schematische Streckenzeichnung ohne Online-Karte.
- Der Android-Build und der Laufzeittest konnten in der Erstellungsumgebung nicht ausgeführt werden, weil dort kein Android-SDK und kein Gradle installiert sind. Vor der ersten Nutzung müssen GitHub Actions (Build, Unit-Tests und Lint) erfolgreich durchlaufen und die Importwege auf deinem Samsung praktisch getestet werden.
