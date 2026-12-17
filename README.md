# Lokalny LLM – aplikacja Android do uruchamiania modeli `.gguf`

Natywna aplikacja na Androida (Kotlin + Jetpack Compose) do lokalnego uruchamiania modeli językowych w formacie **GGUF**.
Wnętrze to **llama.cpp** skompilowane przez NDK i wywoływane z Kotliny przez JNI. Model działa w całości na telefonie,
bez internetu i bez żadnego serwera.

## Funkcje

- Import modeli `.gguf` z pamięci telefonu (SAF) z walidacją nagłówka GGUF i paskiem postępu.
- Lista zaimportowanych modeli z rozmiarem, usuwaniem i informacją, który model jest w pamięci.
- Czat z odpowiedziami strumieniowymi (token po tokenie), obsługą polskich znaków i emoji (poprawne sklejanie UTF-8).
- Zatrzymywanie generowania (także w trakcie przetwarzania promptu).
- Szablon czatu brany z metadanych modelu (`llama_model_chat_template`), z fallbackiem na ChatML.
- Obsługa bloków `<think> ... </think>`: rozumowanie jest oddzielane od odpowiedzi i pokazywane w zwijanym bloku,
  a przełącznik **Myślenie** w ustawieniach pozwala je wyłączyć (np. `/no_think` dla Qwen3), co przyspiesza odpowiedzi.
- Optymalizacje llama.cpp: ponowne użycie prefixu KV cache między turami (przeliczany jest tylko nowy fragment),
  kwantyzacja KV cache do Q8_0, flash attention oraz domyślny dobór wątków pod rdzenie wydajne (big/mid).
- Wbudowany **serwer LAN zgodny z OpenAI API** (`/v1/models`, `/v1/chat/completions` ze strumieniowaniem SSE, `/health`),
  działający w usłudze pierwszego planu także przy zgaszonym ekranie i niezależnie od otwartego czatu.
  Opcjonalny klucz API (Bearer) i konfigurowalny port; modele są wczytywane na żądanie.
- Ustawienia: prompt systemowy, temperatura, top-K, top-P, min-P, kara za powtarzanie, maks. liczba tokenów,
  rozmiar kontekstu (2K/4K/8K/16K), liczba wątków CPU, serwer LAN (port, klucz API).
- Pamiętanie ustawień między uruchomieniami, ciemny motyw i Material You (dynamiczne kolory).
- Statystyki po odpowiedzi: liczba tokenów, tokeny/s, tokeny z cache KV, informacja o skróceniu kontekstu.
- Automatyczne budowanie APK przez **GitHub Actions**.

## Szybki start – budowanie na GitHubie (zalecane)

1. Utwórz puste repozytorium na GitHubie (może być prywatne).
2. W katalogu projektu wykonaj:

   ```bash
   git init
   git add .
   git commit -m "Aplikacja LocalLLM"
   git branch -M main
   git remote add origin https://github.com/<twoj-login>/<nazwa-repo>.git
   git push -u origin main
   ```

3. Wejdź w zakładkę **Actions** repozytorium. Workflow **Build APK** uruchomi się automatycznie po pushu
   (albo kliknij **Run workflow**, żeby uruchomić go ręcznie).
4. Po zakończeniu (pierwszy build trwa zwykle ok. 10–20 minut) pobierz artefakt
   **`LocalLLM-debug-<sha>`** z sekcji *Artifacts*. W środku znajdziesz plik `app-debug.apk`.
5. Zainstaluj APK na telefonie:

   ```bash
   adb install -r app-debug.apk
   ```

   albo skopiuj plik na telefon i otwórz go (trzeba zezwolić na instalację z nieznanych źródeł).

Workflow domyślnie buduje tylko `arm64-v8a` (telefony), żeby skrócić czas kompilacji llama.cpp.
Przy ręcznym uruchomieniu możesz w polu `abis` wpisać `arm64-v8a,x86_64`, jeśli chcesz dodać wersję na emulator.
APK z workflow jest podpisany kluczem debug, więc można go zainstalować od razu.

Workflow znajduje się w `.github/workflows/android.yml` i robi kolejno:

- checkout repozytorium,
- instalację JDK 17, Android SDK, platformy `android-36`, build-tools `36.0.0`,
  NDK `29.0.14206865` i CMake `3.22.1`,
- cache Gradle i katalogu `app/.cxx` (szybsze kolejne buildy),
- pobranie llama.cpp w tagu `b13412` przez `scripts/fetch_llama_cpp.sh`,
- `./gradlew assembleDebug -PabiFilter=arm64-v8a`,
- publikację APK jako artefaktu (14 dni retencji).

## Budowanie lokalne

Wymagania:

- Android Studio (AGP 8.13.2, Gradle 8.14.3 – wrapper jest w repo),
- JDK 17,
- Android SDK: platforma 36, build-tools 36.0.0,
- NDK `29.0.14206865`,
- CMake `3.22.1`.

Kroki:

```bash
# 1. Pobierz źródła llama.cpp (tag b13412) do app/src/main/cpp/llama.cpp
./scripts/fetch_llama_cpp.sh

# 2. Zbuduj APK (arm64-v8a + x86_64)
./gradlew assembleDebug

# albo tylko pod telefon:
./gradlew assembleDebug -PabiFilter=arm64-v8a
```

Możesz też po prostu otworzyć katalog projektu w Android Studio – przy pierwszej synchronizacji zainstaluj
wskazane wersje NDK i CMake (SDK Manager → SDK Tools). Katalog `app/src/main/cpp/llama.cpp` jest w `.gitignore`
i nie trafia do repozytorium – pobiera go skrypt (lokalnie) lub workflow (w CI).

## Jak używać aplikacji

1. Przygotuj model w formacie `.gguf`, np. z Hugging Face (szukaj plików z `Q4_K_M` w nazwie).
2. W aplikacji kliknij **Importuj model .gguf** i wybierz plik. Zostanie on skopiowany do prywatnej pamięci aplikacji
   (`files/models`), więc potrzebujesz miejsca na drugą kopię pliku. Po imporcie oryginał możesz usunąć.
3. Kliknij model na liście – aplikacja wczyta go do pamięci i otworzy czat.
4. Pisz wiadomości (Enter nie wysyła – użyj przycisku ze strzałką). W trakcie generowania przycisk zmienia się w **Stop**.
5. Ikona koła zębatego otwiera ustawienia. Zmiana rozmiaru kontekstu lub liczby wątków spowoduje ponowne wczytanie modelu.

### Dobór modeli

- Na telefon dobrze sprawdzają się modele **1–4 mld parametrów** w kwantyzacji **Q4_K_M**.
- Orientacyjne rozmiary plików: 1B ≈ 0,7–1 GB, 3B ≈ 2 GB, 7–8B ≈ 4–5 GB.
- Wczytany model zajmuje mniej więcej tyle RAM co plik (plus KV cache zależny od rozmiaru kontekstu).
  Jeśli aplikacja zamyka się przy wczytywaniu, wybierz mniejszy model lub mniejszy kontekst (np. 2048).
- Przykłady rodzin z dobrymi szablonami czatu: Qwen (2.5/3), Llama 3.x, Gemma 2/3, Phi-3.5/4, Mistral.
- Modele bez rozpoznanego szablonu czatu dostaną format ChatML (`<|im_start|>...`), co może nie być optymalne dla każdej rodziny.

## Architektura projektu

```
.
├── .github/workflows/android.yml        # budowanie APK na GitHub Actions
├── app/
│   ├── build.gradle.kts                 # konfiguracja Androida, CMake, NDK, ABI
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── cpp/
│       │   ├── CMakeLists.txt           # add_subdirectory(llama.cpp) + biblioteka localllm
│       │   ├── llm_jni.cpp              # most JNI: ładowanie modelu, szablon czatu, generowanie
│       │   └── llama.cpp/               # pobierane przez scripts/fetch_llama_cpp.sh (gitignore)
│       ├── java/com/localllm/
│       │   ├── MainActivity.kt
│       │   ├── ChatViewModel.kt          # stan UI, cykl życia modelu, generowanie, anulowanie
│       │   ├── llm/LlamaBridge.kt        # deklaracje funkcji native
│       │   ├── data/                     # modele danych, repozytorium plików, zapis ustawień
│       │   └── ui/                       # ekrany Compose: modele, czat, ustawienia, motyw
│       └── res/
├── scripts/fetch_llama_cpp.sh            # klonuje llama.cpp w tagu b13412
├── gradle/libs.versions.toml             # wersje zależności
└── README.md
```

### Jak to działa

- `llama.cpp` jest wpięte przez `add_subdirectory` w CMake i linkowane statycznie do `liblocalllm.so`.
  Wyłączone są narzędzia, testy, serwer, OpenMP i pobieranie zależności; budowany jest tylko backend CPU.
- `llm_jni.cpp` używa aktualnego API llama.cpp z tagu `b13412`: `llama_model_load_from_file`,
  `llama_init_from_model`, `llama_batch_ext_*` i `llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch)`.
- Prompt jest budowany od zera przy każdej wiadomości z całej historii rozmowy i szablonu czatu modelu,
  a pamięć KV jest czyszczona przed generowaniem. Jeśli prompt nie mieści się w kontekście, najstarsze tokeny
  są obcinane (z zachowaniem BOS), o czym informuje statystyka „skrócono kontekst”.
- Generowanie działa w osobnym zakresie koroutines, niezależnym od cyklu życia ViewModelu. Dzięki temu
  zamknięcie ekranu w trakcie generowania nie powoduje użycia zwolnionego wskaźnika – model jest zwalniany
  dopiero po powrocie z wywołania JNI.
- Anulowanie: flaga `std::atomic<bool>` w sesji jest sprawdzana w pętli generowania i podpięta pod
  `abort_callback` kontekstu, więc przerywa także długie przetwarzanie promptu.

## Ograniczenia i uwagi

- **Tylko CPU** – projekt nie włącza backendów GPU (Vulkan/OpenCL). Na telefonie llama.cpp działa na rdzeniach CPU.
- Brak obsługi modeli multimodalnych (obrazy/dźwięk) i embeddingów – to czat tekstowy.
- Jedna rozmowa na raz; historia nie jest zapisywana na dysk między uruchomieniami aplikacji.
- Brak obsługi „stop sequences” innych niż tokeny końca generowania (EOG) z modelu.
- Wersja llama.cpp jest przypięta do tagu `b13412`. Zmiana tagu w `scripts/fetch_llama_cpp.sh` może wymagać
  dostosowania `llm_jni.cpp`, jeśli API llama.cpp się zmieni.
- Build release ma wyłączoną minifikację; do publikacji w Google Play trzeba dodać własny klucz podpisu i włączyć R8.
- Na urządzeniu z Androidem 9+ (API 28+) i architekturą `arm64-v8a`; `x86_64` działa na emulatorze.

## Rozwiązywanie problemów

- **Workflow nie znajduje NDK/CMake** – sprawdź log kroku „Instalacja pakietów Android SDK”; wersje w workflow
  muszą zgadzać się z `ndkVersion` i `version` CMake w `app/build.gradle.kts`.
- **Błąd `Brak źródeł llama.cpp`** – uruchom `./scripts/fetch_llama_cpp.sh` przed budowaniem lokalnym.
  W GitHub Actions robi to workflow.
- **Aplikacja zamyka się przy wczytywaniu modelu** – za duży model lub kontekst dla dostępnego RAM.
  Zmniejsz kontekst w ustawieniach (np. do 2048) lub użyj mniejszego modelu / kwantyzacji Q4.
- **„to nie jest plik modelu GGUF”** – wybrany plik nie ma nagłówka `GGUF` (np. to plik `.safetensors` lub `.bin`).
- **Model odpowiada dziwnie lub nie kończy odpowiedzi** – sprawdź, czy jego szablon czatu jest obsługiwany przez
  llama.cpp; ewentualnie dostosuj prompt systemowy i temperaturę.
- **Bardzo wolne generowanie** – zmniejsz liczbę wątków (na niektórych telefonach 4 jest szybsze niż 6–8),
  użyj mniejszego modelu lub krótszego kontekstu.

## Licencja

Kod aplikacji możesz wykorzystać dowolnie. `llama.cpp` jest udostępniany na licencji MIT – szczegóły w plikach
źródłowych pobranego projektu.
