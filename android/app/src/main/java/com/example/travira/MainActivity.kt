package com.example.travira

import android.os.*
import android.util.*
import androidx.activity.*
import androidx.activity.compose.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.tooling.preview.*
import androidx.core.view.*
import com.example.travira.auth.*
import com.example.travira.components.*
import com.example.travira.model.*
import com.example.travira.remote.*
import com.example.travira.screens.si.*
import com.example.travira.screens.auth.*
import com.example.travira.screens.home.*
import com.example.travira.screens.places.*
import com.example.travira.screens.profile.*
import com.example.travira.screens.splash.*
import com.example.travira.ui.theme.*
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())

        setContent {
            val tokenManager = remember { TokenManager(this) }
            var themeMode by remember { mutableStateOf(tokenManager.themeMode) }
            val darkTheme = when (themeMode) {
                "dark" -> true
                "light" -> false
                else -> androidx.compose.foundation.isSystemInDarkTheme()
            }
            TraviraTheme(darkTheme = darkTheme) {
                TraviraRoot(
                    themeMode = themeMode,
                    onThemeModeChange = { mode ->
                        themeMode = mode
                        tokenManager.themeMode = mode
                    }
                )
            }
        }
    }

}

/** What the user was trying to do before being sent to login */
enum class PendingAction {
    NONE, SI_CHAT
}

/**
 * Detects typical Render free-tier cold-start / unreachable failures.
 * Used so the UI can show "server is waking up" and auto-retry after ~1 min.
 */
private fun isLikelyColdStart(e: Throwable?): Boolean {
    if (e == null) return false
    if (e is java.net.SocketTimeoutException ||
        e is java.net.UnknownHostException ||
        e is java.net.ConnectException
    ) return true
    if (e is retrofit2.HttpException) {
        return e.code() in listOf(502, 503, 504)
    }
    if (e is java.io.IOException) {
        val m = e.message.orEmpty().lowercase()
        return m.contains("timeout") ||
            m.contains("failed to connect") ||
            m.contains("connection reset") ||
            m.contains("unable to resolve") ||
            m.contains("network is unreachable")
    }
    val m = e.message.orEmpty().lowercase()
    return m.contains("timeout") || m.contains("503") || m.contains("502")
}

/** Wait time before retrying when the free Render service is spinning up. */
private const val COLD_START_WAIT_MS = 75_000L

@Composable
fun TraviraRoot(
    themeMode: String = "system",
    onThemeModeChange: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val tokenManager = remember { TokenManager(context) }

    // 0 = logo splash, 1 = intro video, 2 = main app
    var launchStep by remember { mutableIntStateOf(0) }
    var prefetchedPlaces by remember { mutableStateOf<List<Place>>(emptyList()) }
    var prefetchError by remember { mutableStateOf<String?>(null) }
    var prefetchWaking by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        // First attempt while splash/intro plays
        try {
            val response = RetrofitInstance.placeApi.getPlaces()
            prefetchedPlaces = response.data
            Log.d("TRAVIRA_API", "PREFETCH PLACES: ${response.data.size}")
            return@LaunchedEffect
        } catch (e: Exception) {
            Log.e("TRAVIRA_API", "Prefetch error: ${e.message}")
            if (isLikelyColdStart(e)) {
                prefetchWaking = true
                prefetchError = null
                Log.d("TRAVIRA_API", "Cold start detected — waiting ${COLD_START_WAIT_MS / 1000}s then retry")
                delay(COLD_START_WAIT_MS)
                try {
                    val response = RetrofitInstance.placeApi.getPlaces()
                    prefetchedPlaces = response.data
                    prefetchWaking = false
                    Log.d("TRAVIRA_API", "PREFETCH after wake: ${response.data.size}")
                    return@LaunchedEffect
                } catch (e2: Exception) {
                    Log.e("TRAVIRA_API", "Prefetch retry error: ${e2.message}")
                    prefetchError = ApiErrorHelper.message(e2)
                    prefetchWaking = false
                }
            } else {
                prefetchError = ApiErrorHelper.message(e)
            }
        }
    }

    when (launchStep) {
        0 -> SplashScreen(onFinish = { launchStep = 1 })
        1 -> IntroVideoScreen(onFinish = { launchStep = 2 })
        else -> TraviraApp(
            tokenManager = tokenManager,
            initialPlaces = prefetchedPlaces,
            initialError = prefetchError,
            initialServerWaking = prefetchWaking && prefetchedPlaces.isEmpty(),
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange
        )
    }
}

@Composable
fun TraviraApp(
    tokenManager: TokenManager,
    initialPlaces: List<Place> = emptyList(),
    initialError: String? = null,
    initialServerWaking: Boolean = false,
    themeMode: String = "system",
    onThemeModeChange: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()

    var selectedIndex by remember { mutableIntStateOf(0) }
    var selectedPlace by remember { mutableStateOf<Place?>(null) }
    var placesList by remember { mutableStateOf(initialPlaces) }
    var isLoading by remember { mutableStateOf(initialPlaces.isEmpty()) }
    var errorMessage by remember { mutableStateOf(initialError) }
    var isServerWaking by remember { mutableStateOf(initialServerWaking) }
    var refreshTrigger by remember { mutableIntStateOf(0) }

    var isLoggedIn by remember { mutableStateOf(tokenManager.isLoggedIn) }
    var currentUser by remember { mutableStateOf<User?>(null) }

    var showLogin by remember { mutableStateOf(false) }
    var showForgotPassword by remember { mutableStateOf(false) }
    var showAddPlace by remember { mutableStateOf(false) }
    var editingPlace by remember { mutableStateOf<Place?>(null) }
    var pendingAction by remember { mutableStateOf(PendingAction.NONE) }
    var profileSection by remember { mutableStateOf<ProfileSection?>(null) }

    fun refreshUser() {
        scope.launch {
            if (!tokenManager.isLoggedIn) {
                currentUser = null
                return@launch
            }
            val token = tokenManager.accessToken
            if (token.isNullOrBlank()) return@launch
            try {
                val res = RetrofitInstance.authApi.getCurrentUser("Bearer $token")
                currentUser = res.user
            } catch (e: Exception) {
                Log.e("TRAVIRA_AUTH", "Get current user error: ${e.message}")
                val rt = tokenManager.refreshToken
                if (!rt.isNullOrBlank()) {
                    try {
                        val refreshed = RetrofitInstance.authApi.refreshToken(RefreshRequest(rt))
                        tokenManager.accessToken = refreshed.accessToken
                        val res = RetrofitInstance.authApi.getCurrentUser("Bearer ${refreshed.accessToken}")
                        currentUser = res.user
                    } catch (_: Exception) {
                        tokenManager.clear()
                        isLoggedIn = false
                        currentUser = null
                    }
                }
            }
        }
    }

    LaunchedEffect(isLoggedIn) {
        if (isLoggedIn) refreshUser() else currentUser = null
    }

    LaunchedEffect(refreshTrigger) {
        if (refreshTrigger == 0 && placesList.isNotEmpty()) {
            isLoading = false
            isServerWaking = false
            return@LaunchedEffect
        }
        isLoading = true
        errorMessage = null
        isServerWaking = false
        try {
            val response = RetrofitInstance.placeApi.getPlaces()
            placesList = response.data
            isServerWaking = false
            Log.d("TRAVIRA_API", "TOTAL PLACES: ${response.data.size}")
        } catch (e: Exception) {
            Log.e("TRAVIRA_API", e.message ?: "API ERROR")
            if (isLikelyColdStart(e) && placesList.isEmpty()) {
                // Show wake-up UI, wait ~1–1.5 min, then retry once
                isServerWaking = true
                errorMessage = null
                Log.d("TRAVIRA_API", "Cold start — waiting then retrying getPlaces()")
                delay(COLD_START_WAIT_MS)
                try {
                    val response = RetrofitInstance.placeApi.getPlaces()
                    placesList = response.data
                    isServerWaking = false
                    Log.d("TRAVIRA_API", "TOTAL PLACES after wake: ${response.data.size}")
                } catch (e2: Exception) {
                    Log.e("TRAVIRA_API", "Retry after wake failed: ${e2.message}")
                    errorMessage = ApiErrorHelper.message(e2)
                    isServerWaking = false
                }
            } else {
                errorMessage = ApiErrorHelper.message(e)
                isServerWaking = false
            }
        } finally {
            isLoading = false
        }
    }

    fun requireAuth(action: PendingAction) {
        if (tokenManager.isLoggedIn) {
            when (action) {
                PendingAction.SI_CHAT -> selectedIndex = 1
                else -> {}
            }
        } else {
            pendingAction = action
            showLogin = true
        }
    }

    fun onLoginSuccess() {
        isLoggedIn = true
        showLogin = false
        when (pendingAction) {
            PendingAction.SI_CHAT -> selectedIndex = 1
            else -> {}
        }
        pendingAction = PendingAction.NONE
        refreshUser()
    }

    val wishlistIds = remember(currentUser) {
        currentUser?.wishlist?.map { it._id }?.toSet() ?: emptySet()
    }
    val visitedIds = remember(currentUser) {
        currentUser?.visitedPlaces?.mapNotNull { it.place?._id }?.toSet() ?: emptySet()
    }

    when {

        showForgotPassword -> {
            BackHandler { showForgotPassword = false }
            ForgotPasswordScreen(
                onBack = { showForgotPassword = false }
            )
        }

        showLogin -> {
            // Consume system back so Activity is NOT finished (app looked like it "closed")
            BackHandler(enabled = true) {
                Log.d("TRAVIRA_AUTH", "LoginScreen system Back → dismiss login only")
                showLogin = false
                pendingAction = PendingAction.NONE
            }
            LoginScreen(
                tokenManager = tokenManager,
                onLoginSuccess = { onLoginSuccess() },
                onBack = {
                    Log.d("TRAVIRA_AUTH", "LoginScreen UI back → dismiss login only")
                    showLogin = false
                    pendingAction = PendingAction.NONE
                },
                onForgotPassword = {
                    showLogin = false
                    showForgotPassword = true
                }
            )
        }


        editingPlace != null -> {
            val placeBeingEdited = editingPlace!!
            BackHandler { editingPlace = null }
            EditPlaceScreen(
                place = placeBeingEdited,
                tokenManager = tokenManager,
                onBack = { editingPlace = null },
                onSaved = { updated ->
                    editingPlace = null
                    selectedPlace = updated
                    refreshTrigger++
                    refreshUser()
                }
            )
        }

        showAddPlace -> {
            BackHandler { showAddPlace = false }
            AddPlaceScreen(
                tokenManager = tokenManager,
                onBack = { showAddPlace = false },
                onSubmitted = {
                    showAddPlace = false
                    refreshTrigger++
                    refreshUser()
                }
            )
        }

        selectedPlace != null -> {
            BackHandler { selectedPlace = null }
            PlaceScreen(
                place = selectedPlace!!,
                onBackClick = {
                    selectedPlace = null
                    // Reload list so other screens see latest visitors/ratings
                    refreshTrigger++
                    refreshUser()
                },
                tokenManager = tokenManager,
                isWishlistedInitially = selectedPlace!!._id in wishlistIds,
                isVisitedInitially = selectedPlace!!._id in visitedIds,
                onRequireLogin = {
                    pendingAction = PendingAction.NONE
                    showLogin = true
                },
                onEditClick = { place ->
                    editingPlace = place
                },
                onDeleted = {
                    selectedPlace = null
                    refreshTrigger++
                    refreshUser()
                },
                onStatsChanged = { placeId, visitors, avgRating, ratingsCount ->
                    placesList = placesList.map { p ->
                        if (p._id == placeId) {
                            p.copy(
                                visitorsCount = visitors,
                                averageRating = avgRating,
                                rating = avgRating,
                                ratingsCount = ratingsCount
                            )
                        } else p
                    }
                    selectedPlace = selectedPlace?.let { sp ->
                        if (sp._id == placeId) {
                            sp.copy(
                                visitorsCount = visitors,
                                averageRating = avgRating,
                                rating = avgRating,
                                ratingsCount = ratingsCount
                            )
                        } else sp
                    }
                },
            )
        }


        profileSection == ProfileSection.WISHLIST -> {
            BackHandler { profileSection = null }
            WishlistScreen(
                tokenManager = tokenManager,
                onBack = {
                    profileSection = null
                    refreshUser()
                },
                onPlaceClick = { selectedPlace = it }
            )
        }

        profileSection == ProfileSection.VISITED -> {
            BackHandler { profileSection = null }
            VisitedPlacesScreen(
                tokenManager = tokenManager,
                onBack = {
                    profileSection = null
                    refreshUser()
                },
                onPlaceClick = { selectedPlace = it }
            )
        }

        profileSection == ProfileSection.REVIEWS -> {
            BackHandler { profileSection = null }
            ReviewsScreen(
                tokenManager = tokenManager,
                onBack = {
                    profileSection = null
                    refreshUser()
                },
                onPlaceClick = { selectedPlace = it }
            )
        }

        else -> {
            // On main tabs, back goes to Home first instead of exiting the app
            BackHandler(enabled = selectedIndex != 0) {
                selectedIndex = 0
            }
            Box(modifier = Modifier.fillMaxSize()) {
                when (selectedIndex) {
                    0 -> {
                        HomeScreen(
                            places = placesList,
                            isLoading = isLoading || isServerWaking,
                            isServerWaking = isServerWaking,
                            errorMessage = errorMessage,
                            onPlaceClick = { selectedPlace = it },
                            onRetry = { refreshTrigger++ },
                            onRefresh = { refreshTrigger++ },
                            onAddClick = { showAddPlace = true },
                            isAdmin = tokenManager.isAdmin,
                            userName = currentUser?.name
                                ?: tokenManager.userName
                                ?: if (isLoggedIn) "Traveler" else "Guest",
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    1 -> {
                        if (!tokenManager.isLoggedIn) {
                            LaunchedEffect(Unit) {
                                requireAuth(PendingAction.SI_CHAT)
                                selectedIndex = 0
                            }
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                androidx.compose.material3.Text("Login required for Travira SI")
                            }
                        } else {
                            SIChatScreen(
                                tokenManager = tokenManager,
                                onRequireLogin = {
                                    requireAuth(PendingAction.SI_CHAT)
                                    selectedIndex = 0
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                    2 -> {
                        ProfileScreen(
                            isLoggedIn = isLoggedIn,
                            user = currentUser ?: if (isLoggedIn) User(
                                name = tokenManager.userName ?: "Traveler",
                                email = tokenManager.userEmail ?: ""
                            ) else null,
                            tokenManager = tokenManager,
                            themeMode = themeMode,
                            onThemeModeChange = onThemeModeChange,
                            onLoginClick = {
                                // Open login without leaving Profile tab; never finish Activity
                                pendingAction = PendingAction.NONE
                                showForgotPassword = false
                                showLogin = true
                            },
                            onLogoutClick = {
                                // Clear local session immediately so UI stays responsive
                                val token = tokenManager.accessToken
                                val rt = tokenManager.refreshToken
                                tokenManager.clear()
                                isLoggedIn = false
                                currentUser = null
                                profileSection = null
                                showLogin = false
                                showForgotPassword = false
                                pendingAction = PendingAction.NONE
                                // Best-effort server logout (ignore errors)
                                if (!token.isNullOrBlank() && !rt.isNullOrBlank()) {
                                    scope.launch {
                                        try {
                                            RetrofitInstance.authApi.logout(
                                                "Bearer $token",
                                                RefreshRequest(rt)
                                            )
                                        } catch (_: Exception) {
                                        }
                                    }
                                }
                            },
                            onSectionClick = { section -> profileSection = section },
                            onAdminClick = { showAddPlace = true },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                TraviraBottomBar(
                    selectedIndex = selectedIndex.coerceIn(0, 2),
                    onItemSelected = { index ->
                        if (index == 0 && selectedIndex == 0) {
                            refreshTrigger++
                        }
                        if (index == 1 && !tokenManager.isLoggedIn) {
                            requireAuth(PendingAction.SI_CHAT)
                            return@TraviraBottomBar
                        }
                        selectedIndex = index
                    },
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun TraviraAppPreview() {
    TraviraTheme { }
}
