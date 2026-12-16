# CLAUDE.md

On-device LLM chat app for Android (Gemma 4 on Google AI Edge LiteRT-LM). Kotlin, Jetpack
Compose, Koin, Room, WorkManager. Multi-module, Clean Architecture.

## Build & run

- Only flavor in `:app` is `production`, so variants are `productionDebug` / `productionRelease`.
  - Build: `./gradlew :app:assembleProductionDebug`
  - Install: `./gradlew :app:installProductionDebug`
  - Compile one module: `./gradlew :feature:chat:compileProductionDebugKotlin`
- `local.properties` must contain `HUGGING_FACE_TOKEN=...` (model download). Never commit it, never
  print its contents.
- Release signing uses `keystore.properties` + `release.jks` (see `build.sh`). Never commit either,
  and don't run `build.sh` unless asked.
- There are no unit/UI tests yet. If you add them, use JUnit4 + MockK + coroutines-test (versions
  already in `gradle/libs.versions.toml`).
- Verify changes by compiling the affected modules at minimum. LLM inference needs a real device;
  the model (~2.5GB, see `LlmModel` / `DownloadManagerHelper.activeModel`) downloads on first open
  of the Chat screen.

## Modules

- `:app` — entry point, Koin startup, wires navigation.
- `:core:*` — `coroutines` (base use cases, `Result` helpers), `database` (Room), `di` (Koin
  helpers), `filestore`, `navigation` (routes + nav graphs), `ui` (theme, shared components,
  `BaseViewModel`), `util`.
- `:feature:*` — `home`, `chat` (LLM inference + skill parsing), `download` (WorkManager model
  download), `settings`, `tooling` (native tool impls: Jsoup web search, Calendar provider).
- `:core:navigation` depends on every UI feature and is the only place screens are wired together.

## Gradle rules

- Convention plugins live in `build-logic/src/main/kotlin/`: `kotlin-convention`, `core-module`,
  `core-compose-module`, `feature-module`. Put shared build logic there, not in module scripts.
- Feature `build.gradle.kts` = `plugins { id("feature-module") }` + a `dependencies {}` block only.
- All versions go in `gradle/libs.versions.toml`. No hard-coded versions in build scripts.
- Use type-safe project accessors (`projects.core.database`), not `project(":core:database")`, in
  module scripts.
- New modules must be added to `settings.gradle.kts`. Namespace is derived automatically:
  `com.mobiledevpro.<module_name>`.
- JVM target 17, Kotlin language/API 2.2, `-Xcontext-receivers` enabled.

## Architecture rules

Creating a new feature module → use the `module-scaffolding` skill (`.claude/skills/module-scaffolding`).
It holds the full blueprint; the essentials:

- Package layout under `com.mobiledevpro.<feature>`: `di/Module.kt`, `domain/usecase/`,
  `domain/model/`, `ui/<Feature>Screen.kt`, `ui/component/`, `ui/state/`, `ui/vm/`.
- `domain/` is pure Kotlin: no `android.*` or `androidx.compose.*` imports.
- Use cases extend `BaseCoroutinesFLowUseCase<Params, Result>(Dispatchers.IO)` (or
  `BaseCoroutinesUseCase`) and override `buildUseCaseFlow`. Callers use `execute()`, which returns
  `Flow<Result<T>>`. Use `None` for no params. Name them `<Verb><Thing>UseCase`.
- ViewModels extend `BaseViewModel<State>`, override `initialState` and `observeState()`. State
  types implement `UIState` and are immutable (sealed interface / data classes).
- State via `StateFlow`; one-off events via `SharedFlow`/`Channel`. No LiveData.
- Wrap fallible work with `resultOf {}` / `mapResult` / `andThen` from `core:coroutines`, not raw
  `runCatching`.

## DI (Koin)

- Each feature exposes one `val feature<Name>Module = module { ... }` in `di/Module.kt`.
- Prefer constructor DSL: `viewModelOf`, `factoryOf`, `singleOf`, `scopedOf`. Import `viewModelOf`
  from `org.koin.core.module.dsl`, not the androidx variant.
- Feature modules are loaded lazily per screen via `rememberNavViewModel<VM>(modules = { ... })`
  from `core:di`, and scoped to the ViewModel (`scope<XViewModel> { ... }`, see `feature/chat`).
  Don't register feature modules globally in `:app`. Exception: modules declaring WorkManager
  workers (`featureDownload`) are included in `:app`'s `coreModule`, since WorkManager restarts
  workers on app start, before any screen loads its modules.

## Navigation

- Add a `navigationRoute<Name>` const and a `Screen` object in `core/navigation/.../Route.kt`.
- Add a `NavGraphBuilder.<feature>Route(onNavigateTo: (Screen) -> Unit)` in
  `core/navigation/.../screen/`, and register it in `graph/HomeNavGraph.kt` (or `RootNavGraph.kt`).
- Screens receive state + lambdas, never a `NavController`.

## Compose rules

- Each screen: stateful entry composable (collects state) + private stateless `...Content`.
- `collectAsStateWithLifecycle()`, never `collectAsState()`.
- Small UI pieces go in `ui/component/`, one per file, no ViewModel/Koin access, each with a
  `@Preview`. Reuse `core:ui` components (`AppButton`, `AppBar`, `CardItem`, …) before writing new ones.
- No hard-coded user-facing strings or colors: `stringResource(...)`, `MaterialTheme.colorScheme.*`.
- Keep composables stable (immutable params, collections wrapped in stable holders like
  `ChatMessageCollection`). Compose compiler metrics land in `<module>/build/compose_metrics`.

## Dependencies between modules

- Features must not depend on other UI features. Exceptions that already exist: `:feature:chat`
  uses `:feature:tooling` and `:feature:download` as non-UI service modules. Don't add new
  feature→feature edges; move shared code to `:core:*` instead.

## LLM agent skills (in-app)

- In-app tools are declared as `feature/chat/src/main/assets/skills/<folder>/SKILL.md`, parsed by
  `chat/util/SkillLoader.kt`.
- Frontmatter: `name` (snake_case function name the model calls), `description`, and `parameters`
  as a JSON schema (`OBJECT`/`STRING` types are lowercased by the loader). Body = instructions to
  the model.
- Adding a tool = new SKILL.md + implementation in `:feature:tooling` (`ToolSnippet`) + a branch in
  `executeTool()` in `chat/domain/usecase/RunLlmUseCase.kt` (+ system-prompt hint
  in `chat/domain/model/PromptWrapper.kt` if needed). Keep them in sync.
- LiteRT-LM rules (see the `litert-lm` skill): `Engine`/`Conversation` are touched only on
  `RunLlmUseCase`'s single-thread dispatcher, closed once each, and never while answering.
  Tool calls are handled manually (`automaticToolCalling = false`).
- Known limits: the model sometimes answers calendar questions without calling `view_calendar`.

## Code style

- Kotlin official code style. Match surrounding code: naming, comment density, file headers
  (existing files carry the copyright header; keep it when editing).
- Blocking/IO work off the main thread (`Dispatchers.IO` via use cases). Use-case `execute()` throws
  if its dispatcher is `Main`.
- Don't commit, push, or change `.idea/` files unless asked.
