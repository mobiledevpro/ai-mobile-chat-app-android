---
name: module-scaffolding
description: Create a new feature module in app/feature
metadata:
  author: Dmitriy Chernysh
  last-updated: '2026-08-31'
  keywords:
    - create a new feature module
    - new feature module
---

# AI Coding Rules & Architectural Blueprint

## 1. High-Level Stack & Architecture

* **Language:** 100% Modern Kotlin (Coroutines, Flow).
* **UI Framework:** Jetpack Compose (Unidirectional Data Flow).
* **Architecture:** Clean Architecture with Feature-based Modularization (`di`, `domain`, `ui`).
* **Dependency Injection:** Koin DSL.
* **Async & State:** `StateFlow` for state, `SharedFlow` / `Channel` for one-off events. **Do NOT
  use legacy LiveData.**

## 2. Feature Module Structure & Package Conventions

Every feature module located under `:feature:<feature_name>` MUST strictly adhere to this package
layout under `com.mobiledevpro.<feature_name>`:

```text
com.mobiledevpro.<feature_name>/
├── di/
│   └── Module.kt               <-- Koin DI module definitions
├── domain/
│   └── usecase/                <-- Feature domain use cases
│       └── <Verb><Action>UseCase.kt
└── ui/
    ├── component/              <-- Self-contained, reusable sub-composables
    │   ├── AppCard.kt
    │   └── ButtonAdd.kt
    ├── state/                  <-- Immutable UI state models
    │   └── <Feature>UIState.kt
    ├── vm/                     <-- ViewModel implementations
    │   └── <Feature>ViewModel.kt
    └── <Feature>Screen.kt      <-- Main screen entry point
```

### Feature build.gradle.kts

The `build.gradle.kts` file for every feature module MUST strictly only contain the following code,
as all logic is abstracted into convention plugins:

```kotlin
plugins {
    id("feature-module")
}

dependencies {

}
```

## 3. Dependency Injection Rules (Koin)

All feature module dependencies MUST be declared inside `di/Module.kt`.

ViewModel Injection: Use constructor bindings with `viewModelOf(::<Feature>ViewModel)`.
**Constraint:** MUST import `org.koin.core.module.dsl.viewModelOf`. DO NOT use the `androidx`
version.

UseCase Injection: Use constructor bindings with `factoryOf(::<Feature>UseCase)`.

Rule: Prefer constructor-injected helpers (`factoryOf`, `viewModelOf`, `singleOf`) over verbose
inline lambdas (`factory { ... }`).

```kotlin
// Example di/Module.kt
import org.koin.core.module.dsl.factoryOf
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

val featureAppListModule = module {
    viewModelOf(::AppListViewModel)
    factoryOf(::GetSavedAppListUseCase)
}
```

## 4. UI Layer Guidelines (ui/)

### A. Main Screen Entry (`ui/<Feature>Screen.kt`)

Every screen file sitting in ui/ MUST be split into a Stateful Container and a Stateless Content
composable:

```kotlin
// 1. Stateful Container (Injects ViewModel via Koin)
@Composable
fun AppListScreen(
    uiState: StateFlow<AppListUIState>
) {
    val uiState by uiState.collectAsStateWithLifecycle()
    AppListContent(
        uiState = uiState,
        onAddClick = viewModel::onAddAppClicked
    )
}

// 2. Stateless Content (Accepts raw state data & event callbacks)
@Composable
private fun AppListContent(
    uiState: AppListUIState,
    onAddClick: () -> Unit
) {
    // Layout rendering
}
```

### B. UI Components (`ui/component/`)

Small UI elements (cards, list items, custom buttons, empty states) MUST be stored as individual
files inside `ui/component/`.

Components MUST NOT reference ViewModels or Koin dependencies directly. They accept primitive
values/data models and emit lambda callbacks.

Provide `@Preview` annotations using sample data for every component.

### C. State Definitions (`ui/state/`)

All UI state data structures MUST reside inside `ui/state/` (e.g., `AppListUIState.kt`).

Prefer sealed interfaces or immutable data classes for representing explicit UI states:

```kotlin
sealed interface AppListUIState {
    data object Loading : AppListUIState
    data class Success(val apps: List<AppModel>) : AppListUIState
    data class Error(val message: String) : AppListUIState
}
```

### D. ViewModels (`ui/vm/`)

ViewModels MUST reside inside `ui/vm/` (e.g., `AppListViewModel.kt`).

ViewModels MUST inherit from `BaseViewModel<[Feature]UIState>()`.

ViewModels MUST override `initialState` to provide the default UI state.

ViewModels MUST override `observeState()` to provide a Flow of UI states.

Example:

```kotlin
class AppListViewModel(
    private val getSavedAppListUseCase: GetSavedAppListUseCase
) : BaseViewModel<AppListUIState>() {
    override val initialState: AppListUIState
        get() = AppListUIState.Loading

    override fun observeState(): Flow<AppListUIState> =
        //TODO: combine more use cases here 
        getSavedAppListUseCase.execute()
            .map {
                val appList = it.getOrNull() ?: emptyList()

                if (appList.isEmpty())
                    AppListUIState.Empty
                else
                    AppListUIState.Success(appCollection = AppCollection(list = appList))
            }.flowOn(Dispatchers.IO)
    
}
```

Note: ViewModels not using `BaseViewModel` (rare) MUST use explicit private backing fields from
Kotlin 2.0 for `uiState` to ensure immutability from the outside:

```kotlin
val uiState: StateFlow<AppListUIState>
field = MutableStateFlow<AppListUIState>(AppListUIState.Loading)
```

## 5. Domain Layer Guidelines (domain/usecase/)

Feature-specific domain logic MUST live inside `domain/usecase/`.

While creating a new module, a default use case MUST be created as well in `domain/usecase/`.

Follow the `<Verb><Feature/Action>UseCase` class naming convention (e.g., `GetSavedAppListUseCase`).

Use cases MUST override `fun buildUseCaseFlow(...)` to support clean call syntax. Use the following
structure as an empty template:

```kotlin
class Get[FeatureName]UseCase(
private val database: AppDatabase
) : BaseCoroutinesFLowUseCase<None, List<Data>>(Dispatchers.IO) {

    override fun buildUseCaseFlow(params: None?): Flow<List<Data>> {
        // TODO: implementation here

        return emptyFlow()
    }
}
```

Strict Constraint: No Android framework imports (`android.*, androidx.compose.*`) allowed in
`domain/`. Keep it pure Kotlin.

## 6. Explicit Negative Constraints ("DO NOTs")

❌ DO NOT dump all screen UI logic into a single monolithic `Screen.kt` file. Extract sub-views to
`ui/component/`.

❌ DO NOT introduce cross-feature module dependencies (e.g., `:feature:app_list` MUST NOT depend on
`:feature:app_choose`).

❌ DO NOT call `collectAsState()` in Compose. Always use `collectAsStateWithLifecycle()`.

❌ DO NOT hardcode string literals or hex color codes—use `stringResource(...)` and
`MaterialTheme.colorScheme.*` theme tokens.

❌ DO NOT place ViewModels outside `ui/vm/` or UI state definitions outside `ui/state/`.

❌ DO NOT pass `NavController` instances into child composable components. Pass lambda callbacks
instead.

## 7. Navigation Layer Guidelines (`core:navigation`)

All feature modules MUST be added as a dependency to the `:core:navigation` module to allow for
type-safe screen navigation.

### A. Route Definitions (`core/navigation/.../Route.kt`)

For every new feature screen, define a unique route string and a `Screen` object:

```kotlin
// 1. Define the route string
const val navigationRoute[FeatureName] = "<feature_name>"

// 2. Define the Screen object
object [Feature] : Screen(navigationRoute[FeatureName])
```

### B. Screen Routes (`core/navigation/.../screen/`)

Every feature screen MUST have a corresponding `Route` extension function for `NavGraphBuilder`
(e.g., `[Feature]Route.kt`):

```kotlin
fun NavGraphBuilder.[feature]Route(onNavigateTo: (Screen) -> Unit) {
    composable(
        route = Screen.[Feature].route
    ) {
        // ViewModel and Screen initialization
        val viewModel = rememberNavViewModel<[Feature]ViewModel>(
            modules = { listOf(feature[Feature]Module) }
        )

        [Feature]Screen(
                viewModel = viewModel,
        onBack = { onNavigateTo(Screen.Back()) }
        )
    }
}
```
