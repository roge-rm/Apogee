package com.rm.apogee.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rm.apogee.game.CrashAction
import com.rm.apogee.game.HudFade
import com.rm.apogee.game.HudState
import com.rm.apogee.game.tutorial.Control
import com.rm.apogee.ui.components.ActionRail
import com.rm.apogee.ui.components.ApogeeButton
import com.rm.apogee.ui.components.AttitudeStick
import com.rm.apogee.ui.components.CraftSwitcher
import com.rm.apogee.ui.components.FlightStrip
import com.rm.apogee.ui.components.HoldButton
import com.rm.apogee.ui.components.NavBall
import com.rm.apogee.ui.components.NudgeButton
import com.rm.apogee.ui.components.OutlinedIcon
import com.rm.apogee.ui.components.OutlinedText
import com.rm.apogee.ui.components.PromptActions
import com.rm.apogee.ui.components.PromptSlot
import com.rm.apogee.ui.components.RailActions
import com.rm.apogee.ui.components.RoundHudButton
import com.rm.apogee.ui.components.RoundStageButton
import com.rm.apogee.ui.components.StageTab
import com.rm.apogee.ui.components.StatusActions
import com.rm.apogee.ui.components.StatusRow
import com.rm.apogee.ui.components.VerticalAxisSlider
import com.rm.apogee.ui.components.WarpButton
import androidx.compose.ui.platform.testTag
import com.rm.apogee.ui.components.BottomControls
import com.rm.apogee.ui.components.CHIP_HEIGHT
import com.rm.apogee.ui.components.HUD_BUTTONS
import com.rm.apogee.ui.components.HUD_CHIPS
import com.rm.apogee.ui.components.HUD_PROMPT
import com.rm.apogee.ui.components.HUD_RAIL
import com.rm.apogee.ui.components.HUD_STRIP
import com.rm.apogee.ui.components.HUD_THROTTLE
import androidx.compose.ui.zIndex
import com.rm.apogee.ui.components.LocalPointing
import com.rm.apogee.ui.components.Pointing
import com.rm.apogee.ui.components.PointingRing
import com.rm.apogee.ui.components.RAIL_BUTTON
import com.rm.apogee.ui.components.pointedAt
import com.rm.apogee.ui.components.seeThrough
import com.rm.apogee.ui.components.typing
import com.rm.apogee.ui.components.promptKey
import com.rm.apogee.ui.components.LocalCardUp
import com.rm.apogee.ui.components.behindCard
import com.rm.apogee.ui.components.padFocus
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.TelemetryTextStyle
import com.rm.apogee.ui.theme.alpha
import com.rm.apogee.ui.theme.pale
import com.rm.apogee.ui.theme.SeeThrough
import kotlin.math.roundToInt
import com.rm.apogee.platform.System
import com.rm.apogee.platform.format

/**
 * The overlay drawn over the world. It's transparent (a ComposeView above the GLSurfaceView), so
 * every panel has its own scrim.
 *
 * Everything sits in the corners and along the sides, leaving the middle for the craft. Throttle
 * and attitude are on opposite edges so the thumbs never cross, and they swap in left-hand mode.
 */
@Composable
fun FlightScreen(
    hud: HudState,
    controlOpacity: Float,
    showDebugOverlay: Boolean,
    leftHandMode: Boolean,
    /** Let the controls fade back when they haven't been touched for a few seconds. */
    fadeWhenIdle: Boolean = true,
    /** A controller's flying, so the touch stick and roll buttons step aside. */
    hideTouchStick: Boolean = false,
    onThrottleChange: (Float) -> Unit,
    onAttitude: (pitch: Float, yaw: Float) -> Unit,
    onRoll: (Float) -> Unit,
    onStage: () -> Unit,
    onToggleSas: () -> Unit,
    /** Hold a navball marker. */
    onSasMode: (com.rm.apogee.core.world.SasMode) -> Unit = {},
    /** The next navball frame. */
    onCycleFrame: () -> Unit = {},
    /** Craft that can be targeted, nearest first, asked for when the picker opens. */
    targetChoices: () -> List<com.rm.apogee.game.GameSession.TargetChoice> = { emptyList() },
    /** Steer by a craft, or -1 for none. */
    onTarget: (Long) -> Unit = {},
    /** The worlds' names on the map, placed on a screen this wide and high. */
    mapLabels: (Float, Float, Float) -> List<com.rm.apogee.game.GameSession.MapLabel> = { _, _, _ -> emptyList() },
    onMapSelect: (String) -> Unit = {},
    /** Allows or refuses someone's warp request, by its id. */
    onWarpAnswer: (Int, Boolean) -> Unit = { _, _ -> },
    onToggleBrakes: () -> Unit,
    /** Arm the thrusters, or stand them down. */
    onToggleRcs: () -> Unit = {},
    /** Drive the wheels backwards, or forwards again. */
    onToggleReverse: () -> Unit = {},
    /** Fold the sun wings and dishes out, or away. */
    onToggleDeploy: () -> Unit = {},
    /** Put the gear down, or fold it up. */
    onToggleGear: () -> Unit = {},
    /** Switch the drills, and the converters. */
    onToggleDrill: () -> Unit = {},
    onToggleRefine: () -> Unit = {},
    onDive: () -> Unit = {},
    onRise: () -> Unit = {},
    onHoldDepth: () -> Unit = {},
    /** Flaps down or up, an action group switched, and the winch wound in or held. */
    onToggleFlaps: () -> Unit = {},
    onGroup: (Int) -> Unit = {},
    onWinch: () -> Unit = {},
    /** The keeper core holding the craft still, or not. */
    onStationKeep: () -> Unit = {},
    /** Lights on or off, and set to off, on or by themselves. */
    onLights: () -> Unit = {},
    onLightMode: (com.rm.apogee.core.part.LightMode) -> Unit = {},
    /** The winch's line hooked on, or let go. */
    onHook: () -> Unit = {},
    onReleaseLine: () -> Unit = {},
    onRightCraft: () -> Unit = {},
    /** Hold a plane's height and heading, or stop. */
    onCruise: (Boolean) -> Unit = {},
    /** Empty the craft's ore and water into a base or docked craft, or switch a base's refinery. */
    onUnload: (Boolean) -> Unit = {},
    onRefine: (com.rm.apogee.core.world.ServerMessage.BaseStatus, Boolean) -> Unit = { _, _ -> },
    /** With the thrusters armed, the stick slides the craft (true) or turns it. */
    onStickMode: (Boolean) -> Unit = {},
    /** The stick read by the screen (true) or by the craft's nose. */
    onSteering: (Boolean) -> Unit = {},
    /** The camera's next way of following the craft. */
    onCameraMode: () -> Unit = {},
    /** Let go at a docking part. */
    onUndock: (Int) -> Unit = {},
    onFound: (Boolean) -> Unit = {},
    onRefuel: (Boolean) -> Unit = {},
    /** Shared with another player: who flies it ("me", "them" or "both"). */
    onDockPilot: (String) -> Unit = {},
    /** A weather warning tapped: the map, turned round it. */
    onWeatherWarning: (com.rm.apogee.game.WeatherWarnings.Warning) -> Unit = {},
    onToggleMap: () -> Unit,
    /** On the map, look at the next thing: the craft, its world, the target, the worlds round it. */
    onMapFocus: () -> Unit = {},
    onJoin: () -> Unit,
    onExit: () -> Unit,
    onAssembly: (() -> Unit)? = null,
    onSettings: () -> Unit = {},
    /** A tutorial finished: keep flying, or back to the list. */
    onTutorialKeep: () -> Unit = {},
    onTutorials: () -> Unit = {},
    /** Taking a save point, going back to it, and reverting to the launch. */
    rewind: RewindActions = RewindActions(),
    /** Run the world at this many times real time. 0 pauses it. */
    onWarp: (Double) -> Unit = {},
    /** The player's craft, asked for when the list opens. */
    craftChoices: () -> List<CraftSummary> = { emptyList() },
    /** The craft being flown, for the list, asked for when it opens. */
    currentCraft: () -> Long? = { null },
    onFlyCraft: (Long) -> Unit = {},
    onRemoveCraft: (Long) -> Unit = {},
    /** Take the craft being flown out of the world and go back to the menu. */
    onRetire: () -> Unit = {},
    /** Says a line to everyone in the game. */
    onSendChat: (String) -> Unit = {},
    /** The host sends a player out of the game, by client id. */
    onKick: (String) -> Unit = {},
    /** Joins again with a password, after being turned away for one. */
    onJoinWithPassword: (String) -> Unit = {},
    /** Planning burns, and the autopilots. */
    burnActions: com.rm.apogee.ui.components.BurnActions = com.rm.apogee.ui.components.BurnActions(),
    crewActions: com.rm.apogee.ui.components.CrewActions = com.rm.apogee.ui.components.CrewActions(),
    /** This player's id, for the program's firsts. [onUnlock] gives null or why it failed. */
    me: String = "",
    onUnlock: (String) -> String? = { null },
    /** Pins a feat as the career's goal, or nothing with null. */
    onPin: (com.rm.apogee.core.career.Feat?) -> Unit = {},
    /** The picture on the Grand Tour's page. */
    craftPictures: CraftPictures = CraftPictures(),
    /** The button or key that works a tutorial step's control, or null for none to name. */
    controlHint: (com.rm.apogee.game.tutorial.Control) -> String? = { null },
) {
    // The control the tutorial's step is about, for the controls to find themselves by.
    val pointing = remember { Pointing() }
    val hinted by rememberUpdatedState(controlHint)
    val pointAt = remember(hud) {
        derivedStateOf {
            // A control under the burn planner, with no button or key to work it, is got to by closing the map.
            hud.tutorial?.point?.let { if (pointing.planning && it.spot in UNDER_PLANNER && hinted(it) == null) Control.MAP else it }
        }
    }.value
    SideEffect { pointing.control = pointAt }
    val card = remember(hud) { derivedStateOf { hud.cardUp } }
    CompositionLocalProvider(LocalPointing provides pointing, LocalCardUp provides card) {
    // BoxWithConstraints, not the configuration's orientation, so it's right in a resized window
    // and in multi-window too.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val portrait = maxWidth < maxHeight
        // Near square, or a small window: less between the corners than on a phone.
        val tight = !portrait && maxWidth < TIGHT_WIDTH
        // Remembered, so the rail, status row and prompts get the same holders and can skip.
        val sas = remember(onToggleSas, onSasMode, targetChoices, onTarget, onStickMode, onCruise, onSteering, burnActions) {
            SasActions(onToggleSas, onSasMode, targetChoices, onTarget, onStickMode, onCruise, onSteering, burnActions.onAutoLand)
        }
        val railActions = remember(onToggleBrakes, onToggleReverse, onToggleRcs, onToggleDeploy, onToggleGear, onToggleDrill, onToggleRefine, crewActions, onDive, onRise, onHoldDepth, onToggleFlaps, onGroup, onWinch, onStationKeep, onLights, onLightMode) {
            RailActions(
                onBrakes = onToggleBrakes, onReverse = onToggleReverse, onRcs = onToggleRcs, onDeploy = onToggleDeploy, onGear = onToggleGear,
                onDrill = onToggleDrill, onRefine = onToggleRefine, onJump = crewActions.onJump, onFlag = crewActions.onFlag,
                onDive = onDive, onRise = onRise, onHold = onHoldDepth,
                onFlaps = onToggleFlaps, onGroup = onGroup, onWinch = onWinch, onStationKeep = onStationKeep,
                onLights = onLights, onLightMode = onLightMode,
            )
        }
        val statusActions = remember(crewActions, onUndock, onFound, onRefuel, onUnload, onRefine, onDockPilot, onWeatherWarning) {
            StatusActions(crewActions, onUndock, onFound, onRefuel, onUnload, onRefine, onDockPilot, onWeatherWarning)
        }
        val promptActions = remember(onJoin, onFound, crewActions, onHook, onReleaseLine, onRightCraft, onTutorialKeep, onTutorials, onWarpAnswer) {
            PromptActions(
                onJoin, onFound, crewActions.onBoard, crewActions.onGrab, onHook, onReleaseLine, onRightCraft, crewActions.onClimbOut,
                onTutorialKeep = onTutorialKeep, onTutorials = onTutorials, onWarpAnswer = onWarpAnswer,
            )
        }

        if (hud.connectionError != null) {
            ConnectionProblem(hud.connectionError!!, hud.padActive, onExit, if (hud.needsPassword) onJoinWithPassword else null, sentOut = hud.sentOut)
            return@BoxWithConstraints
        }
        // The program, over the flight. In someone else's world it's the only way to see it.
        val career = hud.career
        val tour = career?.grandTour
        if (hud.tourOpen && tour != null) {
            com.rm.apogee.ui.BackHandler { hud.tourOpen = false }
            GrandTourScreen(tour, career, hud.logbook, craftPictures, onClose = { hud.tourOpen = false })
            return@BoxWithConstraints
        }
        if (hud.programOpen && career != null) {
            com.rm.apogee.ui.BackHandler { hud.programOpen = false }
            ProgramScreen(career, hud.worldFirsts, me, onUnlock, pinned = hud.goal, onPin = onPin, logbook = hud.logbook, onTour = { hud.tourOpen = true }, onClose = { hud.programOpen = false })
            return@BoxWithConstraints
        }
        val logbook = hud.logbook
        if (hud.logbookOpen && logbook != null) {
            com.rm.apogee.ui.BackHandler { hud.logbookOpen = false }
            LogbookScreen(logbook, hud.placesFound, onClose = { hud.logbookOpen = false })
            return@BoxWithConstraints
        }
        if (hud.connecting || !hud.surfaceReady) {
            // Opaque. Until the terrain patch lands, the live GL view behind shows the craft over
            // a globe too coarse to have ground under it, and that looks broken.
            Box(
                Modifier
                    .fillMaxSize()
                    .background(ApogeeColors.BackdropBottom),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = ApogeeColors.Accent)
                    Spacer(Modifier.height(20.dp))
                    Text(
                        if (hud.connecting) "Joining\u2026" else "Shaping the ground\u2026",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.alpha(ApogeeAlpha.BODY),
                    )
                }
            }
            return@BoxWithConstraints
        }

        if (hud.exitMenuOpen) ExitMenu(hud, rewind, onExit, onAssembly, onSettings, onClose = { hud.exitMenuOpen = false })

        // --- fading when idle -----------------------------------------------
        //
        // Five minutes untouched and the controls fade. A touch, a new warning or prompt, or the
        // engines running brings them back.
        var idle by remember { mutableStateOf(false) }
        // Where the top right's strip and chips end, in px, so the prompts can clear them.
        var rightBottom by remember { mutableStateOf(0f) }
        // The strip goes in a row of its own under the buttons where the widest it gets doesn't fit
        // beside them. Upright it always does.
        val density = androidx.compose.ui.platform.LocalDensity.current
        val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
        val cutout = WindowInsets.displayCutout
        val across = maxWidth - with(density) { (cutout.getLeft(density, direction) + cutout.getRight(density, direction)).toDp() } - 24.dp
        // Leave, map, camera, craft and warp. Chat sits by the strip and takes the warp's place, but both count while they show.
        val topButtons = TOP_BUTTONS + (if (career != null) 1 else 0) + (if (hud.multiplayer && hud.warpAllowed) 1 else 0)
        val cutouts = com.rm.apogee.ui.cutouts()
        val holes = cutouts.filter { it.top <= 0f && it.height < with(density) { maxHeight.toPx() } / 2 }.sumOf { it.width.toDouble() }.toFloat()
        val buttonsWide = (Dimens.HudIconSize + Dimens.HudGroupGap) * topButtons + with(density) { holes.toDp() }
        val stripWide = com.rm.apogee.ui.components.widestStrip()
        val stripUnder = portrait || across < buttonsWide + stripWide
        // Nearly square: the prompts stay low and the burn panel takes the bottom of the map.
        val square = !portrait && stripUnder && maxWidth < maxHeight * SQUARE_SHAPE
        // With the strip under them, the buttons and Chat close up to stay in one row, or take two.
        val leftInset = cutout.getLeft(density, direction)
        val (buttonGap, buttonRows) = remember(stripUnder, topButtons, across, cutouts, leftInset, density) {
            if (stripUnder) buttonRows(topButtons, across, cutouts, leftInset, density) else Dimens.HudGroupGap to 1
        }
        val buttonsHigh = Dimens.HudIconSize * buttonRows + com.rm.apogee.ui.components.CUTOUT_ROW_GAP * (buttonRows - 1)
        val stripTwoLines = stripWide - STRIP_SQUEEZE > across
        // What's left of the buttons' row for the craft's name.
        val nameRoom = if (buttonRows > 1) 0.dp else across - buttonsWide - if (stripUnder) 0.dp else stripWide + Dimens.HudGroupGap
        var chipsWide by remember { mutableStateOf(0) }
        val chipsEnd = maxWidth - 12.dp
        val screenHigh = maxHeight
        // Derived, since the chips' width changes with every number on them: whether they reach the
        // prompts in the middle.
        val promptEdge = with(density) { ((across - PROMPT_WIDE * density.fontScale) / 2).toPx() }
        val chipsReachPrompts by remember(promptEdge) { derivedStateOf { chipsWide > promptEdge } }
        // Where the chips have been, at their widest and tallest, and where the switches are, in pixels, for each to keep clear of the other.
        var chipsAt by remember(stripUnder, maxWidth, maxHeight, density) { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
        val chipsHigh by remember(stripUnder, maxWidth, maxHeight, density) { derivedStateOf { chipsAt.height } }
        var switchesAt by remember(stripUnder, leftHandMode, maxWidth, maxHeight, density) { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
        // Where the closed flight strip ends, in pixels, at its tallest so far.
        var stripBottom by remember(stripUnder, maxWidth, maxHeight, density) { mutableStateOf(0f) }
        // Derived, so readouts changing ten times a second only recompose these, and the rest
        // hears only when a key changes.
        val statusKey by remember(hud) { derivedStateOf { statusKey(hud) } }
        val promptKey by remember(hud) { derivedStateOf { promptKey(hud) } }
        LaunchedEffect(statusKey, promptKey) { hud.touched() }
        LaunchedEffect(fadeWhenIdle) {
            while (true) {
                val now = System.nanoTime()
                if (hud.throttle > 0f) hud.fade.wake(now)
                idle = fadeWhenIdle && hud.fade.idle(now)
                kotlinx.coroutines.delay(FADE_POLL_MS)
            }
        }
        val faded by animateFloatAsState(
            targetValue = if (idle) HudFade.faded(controlOpacity) else controlOpacity,
            animationSpec = tween(if (idle) Dimens.MOTION_FADE_MS else FADE_BACK_MS),
            label = "hud fade",
        )
        // Lightning on the craft: the screen flashes white and the instruments flicker a moment.
        val strike = remember { androidx.compose.animation.core.Animatable(0f) }
        var strikesSeen by remember { mutableStateOf(hud.struck) }
        LaunchedEffect(hud.struck) {
            if (hud.struck != strikesSeen) {
                strikesSeen = hud.struck
                strike.snapTo(1f)
                strike.animateTo(0f, tween(STRIKE_MS))
            }
        }
        val flicker = strike.value
        val alpha = if (flicker > 0.05f && (flicker * STRIKE_FLICKERS).toInt() % 2 == 0) faded * 0.25f else faded
        if (flicker > 0f) Box(Modifier.fillMaxSize().background(Color.White.alpha(0.8f * flicker * flicker)))

        // The flight's own buttons take no focus while a card is up, so a controller stays on the card.
        val flightFocus = Modifier.behindCard()
        val cardUp by card
        // The lists have windows of their own, over the card. Closed at the start of a frame, as a
        // window can't go while the screen's being laid out.
        LaunchedEffect(cardUp) { if (cardUp) androidx.compose.runtime.withFrameNanos { hud.closeFlightLists() } }

        if (hud.mapMode) Box(flightFocus) { MapNames(mapLabels, onMapSelect) }
        // With a controller, where A picks.
        if (hud.mapMode && hud.padActive) {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val c = center
                val r = 9.dp.toPx()
                val w = 1.5.dp.toPx()
                val tint = Color.White.alpha(0.7f)
                drawLine(tint, c.copy(x = c.x - r * 2), c.copy(x = c.x - r * 0.6f), w)
                drawLine(tint, c.copy(x = c.x + r * 0.6f), c.copy(x = c.x + r * 2), w)
                drawLine(tint, c.copy(y = c.y - r * 2), c.copy(y = c.y - r * 0.6f), w)
                drawLine(tint, c.copy(y = c.y + r * 0.6f), c.copy(y = c.y + r * 2), w)
            }
        }

        // --- top left: exit, map, craft, warp, and the craft's name ----------
        //
        // Only the horizontal cutout inset, so these sit hard against the top edge. That's the one
        // that matters in landscape. A hole in the top edge the buttons step round: the one that
        // would be under it goes past, and the rest follow.
        Column(
            modifier = flightFocus
                .align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            com.rm.apogee.ui.components.CutoutRow(
                modifier = Modifier.testTag(HUD_BUTTONS).alpha(alpha),
                spacing = buttonGap,
                wrap = buttonRows > 1,
            ) {
                RoundHudButton(
                    // The menu: save points alone in your own world, and always Leave, so one tap
                    // doesn't end a game.
                    onClick = { hud.exitMenuOpen = true },
                    size = Dimens.HudIconSize,
                ) {
                    OutlinedIcon(Icons.Filled.Close, contentDescription = "Leave")
                }
                RoundHudButton(
                    onClick = onToggleMap,
                    size = Dimens.HudIconSize,
                    modifier = Modifier.pointedAt(com.rm.apogee.game.tutorial.Control.MAP),
                    tint = if (hud.mapMode) ApogeeColors.Accent else Color.Unspecified,
                ) {
                    OutlinedIcon(Icons.Filled.Public, contentDescription = "Map view")
                }
                // Camera mode, with its name shown for a moment.
                if (!hud.mapMode) CameraButton(hud.cameraMode, onCameraMode, Dimens.HudIconSize)
                else FocusButton(hud.mapFocus, onMapFocus, Dimens.HudIconSize)
                // The list of craft, and retiring this one.
                if (hud.ownedCraft > 0) {
                    CraftSwitcher(
                        current = currentCraft,
                        craft = craftChoices,
                        onFly = onFlyCraft,
                        onRemove = onRemoveCraft,
                        onRetire = onRetire,
                        size = Dimens.HudIconSize,
                        listOpen = hud.craftListOpen,
                        onListOpen = { hud.craftListOpen = it },
                        retireAsked = hud.retireAsked,
                        onRetireAsked = { hud.retireAsked = it },
                    )
                }
                // Pause and time warp, only in a world nobody else is in.
                if (hud.warpAllowed) {
                    WarpButton(
                        warp = hud.warp,
                        requested = hud.warpRequested,
                        actual = hud.warpActual,
                        expanded = hud.warpPickerOpen,
                        onExpand = { hud.warpPickerOpen = it },
                        onWarp = onWarp,
                        size = Dimens.HudIconSize,
                        canPause = hud.canPause,
                    )
                }
                // The career's program: what to spend the insight you just earned on.
                if (career != null) {
                    RoundHudButton(onClick = { hud.programOpen = true }, size = Dimens.HudIconSize) {
                        OutlinedIcon(Icons.Filled.AccountTree, contentDescription = "Program")
                    }
                }
                // Beside the strip instead where there's room for both.
                if (hud.multiplayer && stripUnder) com.rm.apogee.ui.components.ChatButton(hud, Dimens.HudIconSize)
                // The name is the first to go on a narrow screen, where it'd meet the flight strip.
                if (!portrait && nameRoom >= NAME_NARROWEST && hud.telemetry.craftName.isNotEmpty()) {
                    OutlinedText(
                        hud.telemetry.craftName,
                        style = MaterialTheme.typography.titleSmall,
                        color = Color.White,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = minOf(160.dp, nameRoom))
                            .seeThrough(RoundedCornerShape(Dimens.CornerTight))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            // Clear of the strip and chips when they're under the buttons.
            if (stripUnder && !portrait) Spacer(Modifier.height(STRIP_ROW))
            // Chat that just came in, for a moment.
            if (hud.multiplayer) {
                Spacer(Modifier.height(8.dp))
                com.rm.apogee.ui.components.ChatToasts(hud)
            }
            if (showDebugOverlay) {
                Spacer(Modifier.height(8.dp))
                DebugOverlay(hud)
            }
        }
        if (hud.chatOpen) com.rm.apogee.ui.components.ChatWindow(hud, onSendChat, onKick)
        if (hud.linkLost) LinkLost(hud.linkGone, hud.hostMaybeGone, hud.padActive, onExit)

        // Gone, so no controls, only what happened to it.
        hud.telemetry.destroyed?.let { report ->
            CrashCard(
                hud = hud,
                report = report,
                rewind = rewind,
                onLeave = onExit,
                wide = maxWidth >= CRASH_ONE_ROW,
                // Low, because the wreck is in the middle of the view.
                modifier = Modifier.align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(bottom = 8.dp),
            )
            return@BoxWithConstraints
        }

        // --- top right: the flight strip, and the status chips under it ------
        //
        // A few numbers, tapped open for the rest, then the craft's state in chips. Below the
        // buttons where there's no room beside them.
        Column(
            modifier = flightFocus
                .align(Alignment.TopEnd)
                // Opened out, it reads over the controls.
                .zIndex(if (hud.stripOpen) 1f else 0f)
                .onGloballyPositioned { rightBottom = it.boundsInParent().bottom }
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .padding(top = if (stripUnder) buttonsHigh + 6.dp else 0.dp),
            horizontalAlignment = Alignment.End,
        ) {
            Row(verticalAlignment = Alignment.Top) {
            if (hud.multiplayer && !stripUnder) {
                com.rm.apogee.ui.components.ChatButton(hud, Dimens.HudIconSize, Modifier.alpha(alpha))
                Spacer(Modifier.width(Dimens.HudGroupGap))
            }
            FlightStrip(
                hud.telemetry, hud.stripOpen, { hud.stripOpen = !hud.stripOpen },
                twoColumns = !portrait, power = hud.power,
                modifier = Modifier.testTag(HUD_STRIP).alpha(alpha)
                    // Opened up, it's over the controls for a moment and they stay put.
                    .onGloballyPositioned { if (!hud.stripOpen) stripBottom = maxOf(stripBottom, it.boundsInRoot().bottom) },
                current = if (hud.currentSpeed > 0f) hud.currentSpeed to hud.currentBearing else null,
                sailing = hud.hasSails,
                onSurface = hud.afloat || (hud.driving && hud.telemetry.heightAboveGround < DRIVING_HEIGHT),
                lift = hud.power?.lift ?: -1f,
                perLine = if (stripTwoLines) 2 else STRIP_PER_LINE,
                squeezed = stripWide > across,
            )
            }
            Spacer(Modifier.height(6.dp))
            StatusRow(
                hud, hud.chute, statusActions,
                fadedAlpha = alpha,
                detailHeight = if (portrait) 220.dp else LANDSCAPE_DETAIL_HEIGHT,
                beside = {
                    // Across from the switches there's only what they leave.
                    if (leftHandMode || switchesAt.isEmpty) null
                    else androidx.compose.ui.unit.IntSize(
                        with(density) { (chipsEnd - CHIPS_CLEAR).roundToPx() } - cutout.getRight(density, direction) - switchesAt.right.roundToInt(),
                        (switchesAt.top - stripBottom).roundToInt() - with(density) { 12.dp.roundToPx() },
                    )
                },
                within = {
                    // Down to the stick at its smallest.
                    if (portrait) Int.MAX_VALUE
                    else with(density) { (screenHigh - CORNER_BOTTOM - STICK_SMALLEST - STICK_ENDS - STICK_INSET * 0.5f - 6.dp).roundToPx() } - stripBottom.roundToInt()
                },
                modifier = Modifier.testTag(HUD_CHIPS).onGloballyPositioned {
                    chipsWide = it.size.width
                    val at = it.boundsInRoot()
                    chipsAt = if (chipsAt.isEmpty) at else androidx.compose.ui.geometry.Rect(minOf(chipsAt.left, at.left), at.top, at.right, at.top + maxOf(chipsAt.height, at.height))
                },
            )
        }

        // --- top middle: whatever asks for something now ---------------------
        // In portrait the open readouts reach across the top, so the prompts go below them.
        val promptTop = if (portrait) PORTRAIT_PROMPT_TOP else LANDSCAPE_PROMPT_TOP
        val belowReadouts = with(androidx.compose.ui.platform.LocalDensity.current) { rightBottom.toDp() } + 6.dp
        // Nearly square, the chips reach across the top as well.
        val clearReadouts = stripUnder || tight || chipsReachPrompts
        // Low screens have room for them between the strip and the controls only, so they go level with the chips if there are few.
        val levelWithChips = stripUnder && !portrait && !hud.stripOpen && !chipsReachPrompts
        // Whether the burn panel is open along the bottom. Derived, as the burn's numbers change all the time.
        val planning by remember(hud, square) {
            derivedStateOf {
                square && hud.mapMode && hud.burn != null && hud.mapSelection.selected == null && hud.mapSelection.choices.isEmpty() && !hud.flightListOpen &&
                    (hud.burnUnfolded || hud.mapTool.open == com.rm.apogee.game.MapTool.Open.BURN)
            }
        }
        SideEffect { pointing.planning = planning }
        // Nearly square, a burn or a landing goes beside the chips where it fits, as under them it's over the craft.
        val besideChips by remember(square, density, chipsEnd) {
            derivedStateOf {
                val shows = if (hud.mapMode) hud.burn != null && !planning && hud.mapSelection.selected == null && hud.mapSelection.choices.isEmpty() else hud.burn != null || hud.landing?.soon == true
                square && !hud.stripOpen && shows && (chipsAt.isEmpty || chipsAt.left - with(density) { 18.dp.toPx() } >= with(density) { BURN_CHIP_WIDE.toPx() } * density.fontScale)
            }
        }
        val levelPrompts = levelWithChips || besideChips
        PromptSlot(
            hud, burnActions, promptActions,
            modifier = flightFocus
                .align(if (besideChips) Alignment.TopEnd else Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(top = if (levelPrompts) with(density) { stripBottom.toDp() } + 6.dp else if (clearReadouts) maxOf(promptTop, belowReadouts) else promptTop, start = 12.dp, end = if (besideChips && !chipsAt.isEmpty) maxWidth - with(density) { (chipsAt.left + cutout.getRight(density, direction)).toDp() } + 6.dp else 12.dp, bottom = 6.dp)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                .testTag(HUD_PROMPT)
                // Read over the switches where they reach that high.
                .zIndex(1f),
            controlHint = controlHint,
            square = square,
            flat = besideChips,
        )

        // --- the bottom corners: throttle and switches, stick, navball, stage -
        //
        // Switches on the throttle's inner side, and the navball and STAGE low in the middle.
        // They all stay under the strip and one row of chips.
        val bigText = (density.fontScale - 1f).coerceAtLeast(0f)
        val chipHeight = CHIP_HEIGHT * (1f + bigText)
        // Room for all its lines from the start, so nothing moves when the second fills in.
        val lines = if (stripTwoLines) 2 else 1
        val stripEnd = maxOf(
            with(density) { stripBottom.toDp() },
            (if (stripUnder) buttonsHigh + 6.dp else 0.dp) + STRIP_EDGES + (STRIP_LINE * density.fontScale + 3.dp) * lines,
        )
        val topClear = stripEnd + chipHeight + CHIPS_CLEAR
        // What the chips take past their first row.
        val chipsClear = with(density) { 4.dp.roundToPx() }
        val navLeft = WindowInsets.navigationBars.getLeft(density, direction)
        val moreChips = (with(density) { chipsHigh.toDp() } - chipHeight).let { if (it > chipHeight / 2) it else 0.dp }
        val cornerHeight = maxHeight - with(density) { WindowInsets.navigationBars.getBottom(density).toDp() } - CORNER_BOTTOM - topClear - (if (leftHandMode) moreChips else 0.dp)
        // The switches are across from the chips, so with the strip under the buttons they can go up beside them.
        val railHeight = if (stripUnder && !leftHandMode) cornerHeight + chipHeight + 4.dp else cornerHeight
        // Under the prompts beside the chips, closed up a little if that saves a row.
        var promptsEnd = 0.dp
        val railRoom = if (besideChips) {
            val layers = hud.mapMode && (hud.surveyedHere || hud.currentsHere)
            val prompts = BURN_CHIP_HIGH + BURN_CHIP_WORDS * density.fontScale +
                (if (hud.tutorial != null) com.rm.apogee.ui.components.FLAT_LINE_ENDS + com.rm.apogee.ui.components.FLAT_LINE_WORDS * density.fontScale + com.rm.apogee.ui.components.FLAT_GAP else 0.dp) +
                (if (layers) LAYERS_ENDS + LAYERS_WORDS * density.fontScale else 0.dp)
            promptsEnd = with(density) { stripBottom.toDp() } + 10.dp + prompts
            minOf(railHeight, maxHeight - with(density) { WindowInsets.navigationBars.getBottom(density).toDp() } - CORNER_BOTTOM - promptsEnd)
        } else railHeight
        val railGap = if (besideChips) com.rm.apogee.ui.components.RAIL_CLOSED_GAP else com.rm.apogee.ui.components.RAIL_GAP
        val railTallest = ((railRoom + railGap) / (RAIL_BUTTON + railGap)).toInt().coerceAtLeast(RAIL_SHORTEST)
        // A prompt reaches over the throttle on the narrowest screens.
        val promptDip = if (stripUnder && !portrait && maxWidth < NARROW_SQUARE) PROMPT_ROOM else 0.dp
        // Beside the chips, one reaches the throttle when the chips are wide, or on the left when there are none.
        val underPrompts = if (besideChips) {
            val promptRight = if (chipsAt.isEmpty) maxWidth - 12.dp else with(density) { chipsAt.left.toDp() } - 6.dp
            val spare = promptRight - 12.dp - BURN_CHIP_WIDEST * density.fontScale
            // A step's line is wider and the chip goes under the middle of it.
            val promptLeft = 12.dp + if (hud.tutorial != null) spare / 2 else spare
            if (if (leftHandMode) promptRight > maxWidth - THROTTLE_REACH else promptLeft < THROTTLE_REACH) railRoom else cornerHeight
        } else cornerHeight
        val throttleHeight = minOf(if (portrait) PORTRAIT_THROTTLE_HEIGHT else THROTTLE_HEIGHT, minOf(cornerHeight, underPrompts) - THROTTLE_ENDS - 36.dp * bigText - promptDip).coerceAtLeast(THROTTLE_SHORTEST)
        val railPerColumn = when {
            portrait -> PORTRAIT_RAIL_PER_COLUMN
            // As tall as fits under the top row, to leave the width for the middle.
            tight -> railTallest.coerceAtMost(PORTRAIT_RAIL_PER_COLUMN)
            else -> railTallest.coerceAtMost(LANDSCAPE_RAIL_PER_COLUMN)
        }
        val throttleGroup: @Composable () -> Unit = {
            Row(Modifier.onGloballyPositioned { switchesAt = it.boundsInRoot() }, verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val rail: @Composable () -> Unit = {
                    ActionRail(hud, railActions, perColumn = railPerColumn, columns = if (portrait) 2 else 3, tallest = railTallest, room = if (besideChips) railRoom else Dp.Infinity, modifier = Modifier.testTag(HUD_RAIL))
                }
                if (leftHandMode) rail()
                ThrottleControl(hud, onThrottleChange, throttleHeight)
                if (!leftHandMode) rail()
            }
        }
        val stickRoom = if (leftHandMode) cornerHeight else cornerHeight - moreChips
        val stickInset = if (portrait || tight) PORTRAIT_STICK_INSET else STICK_INSET
        // Smaller where the strip took height from it, with room for a prompt above, or for the navball on the narrowest.
        val stickSize = when {
            portrait -> PORTRAIT_STICK_SIZE
            stripUnder -> (stickRoom - STICK_ENDS - 20.dp * bigText - stickInset * 0.5f - if (leftHandMode || maxWidth < NARROW_SQUARE) NAVBALL_ROOM else PROMPT_ROOM).coerceIn(STICK_SMALLEST, STICK_SIZE)
            moreChips > 0.dp -> (stickRoom - STICK_ENDS - 20.dp * bigText - stickInset * 0.5f).coerceIn(STICK_SMALLEST, STICK_SIZE)
            else -> STICK_SIZE
        }
        val attitude: @Composable () -> Unit = {
            AttitudeCluster(
                hud, onAttitude, onRoll, sas,
                stickSize,
                Modifier.cornerInset(leftHandMode, stickInset),
                touchStick = !hideTouchStick,
                tight = portrait || tight,
            )
        }
        val navball: @Composable () -> Unit = {
            NavBall(
                // Read as it's drawn, so a new attitude each frame only redraws the ball.
                live = { hud.liveTelemetry },
                size = when {
                    portrait -> if (this@BoxWithConstraints.maxWidth < NARROW_WIDTH) NARROW_NAVBALL_SIZE else PORTRAIT_NAVBALL_SIZE
                    tight -> TIGHT_NAVBALL_SIZE
                    else -> NAVBALL_SIZE
                },
                frame = hud.telemetry.frame,
                frameManual = hud.telemetry.frameChosen != com.rm.apogee.core.world.NavFrame.AUTO,
                onCycleFrame = onCycleFrame,
            )
        }
        BottomControls(
            hidden = planning,
            left = if (leftHandMode) attitude else throttleGroup,
            right = if (leftHandMode) throttleGroup else attitude,
            navball = navball,
            // Someone on EVA has nothing to stage.
            stageTab = { if (!hud.isSuit) StageTab(hud.stages, hud.stagesExpanded && !planning && !(square && hud.flightListOpen), { hud.stagesExpanded = !hud.stagesExpanded }) },
            stage = {
                if (!hud.isSuit) RoundStageButton(hud.telemetry.stage, onStage, current = hud.stages.firstOrNull { it.current }, hold = hud.stageHold)
            },
            stacked = portrait,
            side = if (portrait) 12.dp else 16.dp,
            bottom = CORNER_BOTTOM,
            top = maxOf(topClear, promptsEnd),
            tabTop = maxOf(topClear - chipHeight, promptsEnd),
            middleBottom = if (portrait) 12.dp else 10.dp,
            alpha = alpha,
            modifier = flightFocus.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars),
            chips = {
                val at = chipsAt
                if (at.isEmpty) IntRect.Zero
                else IntRect(at.left.toInt(), at.top.toInt(), at.right.toInt(), at.bottom.toInt() + chipsClear).translate(-navLeft, 0)
            },
        )
        if (!hud.panelOpen && (!planning || pointing.control?.spot !in UNDER_PLANNER)) PointingRing(pointing)
    }
    }
}

/** What's showing in the status row, as a key. When it changes, the controls wake up. */
private fun statusKey(hud: HudState): String = buildString {
    val t = hud.telemetry
    if (t.overheating) append("heat")
    if (t.straining) append("load")
    append(t.damaged).append('/').append(t.lost)
    hud.power?.let { if (!it.powered) append("dark"); if (it.low) append("low"); append(it.blocked) }
    append(hud.chute)
    append(hud.joints.size)
    if (hud.nearBase != null) append("base")
}

/** The throttle, with its readout and label. The craft's switches ride beside it, on the [ActionRail]. */
@Composable
private fun ThrottleControl(
    hud: HudState,
    onThrottleChange: (Float) -> Unit,
    height: Dp,
) {
    val throttle = hud.throttle
    // Out of touch, it doesn't move anything, so it's shown faded.
    Column(
        Modifier.testTag(HUD_THROTTLE).pointedAt(com.rm.apogee.game.tutorial.Control.THROTTLE).alpha(if (hud.power?.outOfTouch != null) OUT_OF_TOUCH_ALPHA else 1f)
            .seeThrough(RoundedCornerShape(Dimens.CornerPanel), backing = SeeThrough.LARGE),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        OutlinedText(
            "${(throttle * 100).roundToInt()}%",
            style = TelemetryTextStyle,
            fontWeight = FontWeight.Bold,
            color = ApogeeColors.Accent.pale(0.65f),
        )
        Spacer(Modifier.height(4.dp))
        NudgeButton("+", { onThrottleChange((hud.throttle + THROTTLE_STEP).coerceIn(0f, 1f)) })
        Spacer(Modifier.height(4.dp))
        VerticalAxisSlider(
            value = throttle,
            onValueChange = onThrottleChange,
            modifier = Modifier.width(44.dp).height(height),
            snapToZero = THROTTLE_SNAP,
        )
        Spacer(Modifier.height(4.dp))
        NudgeButton("−", { onThrottleChange((hud.throttle - THROTTLE_STEP).coerceIn(0f, 1f)) })
        Spacer(Modifier.height(4.dp))
        OutlinedText(
            "THR",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
        )
    }
}

/** What the flight's exit menu can do besides leave. */
class RewindActions(
    val onSavePoint: () -> Unit = {},
    val onLoadSavePoint: () -> Unit = {},
    val onRevert: () -> Unit = {},
    /** Starts the tutorial being flown over. */
    val onRestart: () -> Unit = {},
)

/** Asks before going back to the save point ([loading]) or the launch, since everything since is lost. */
@Composable
private fun RewindConfirm(hud: HudState, loading: Boolean, keep: String, rewind: RewindActions, onDone: () -> Unit, onKeep: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(if (loading) "Load the save point?" else "Revert to the launch?") },
        text = {
            Text(
                (if (loading) "Back to ${hud.savePoint}".removeSuffix(".") + "." else "Back to just before this launch.") +
                    if (hud.career != null) " Feats since then are lost." else "",
            )
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = {
                onDone()
                if (loading) rewind.onLoadSavePoint() else rewind.onRevert()
            }) { Text(if (loading) "Load" else "Revert") }
        },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onKeep) { Text(keep) } },
    )
}

/**
 * The X button's menu in your own world: save point, load it, revert to launch, or leave. Going
 * back asks first, since everything since is lost, feats too.
 */
@Composable
private fun ExitMenu(hud: HudState, rewind: RewindActions, onExit: () -> Unit, onAssembly: (() -> Unit)?, onSettings: () -> Unit, onClose: () -> Unit) {
    var confirm by remember { mutableStateOf<String?>(null) }
    val asking = confirm
    if (asking != null) {
        RewindConfirm(hud, asking == "load", hud.going.keep, rewind, onDone = { confirm = null; onClose() }, onKeep = { confirm = null })
        return
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onClose,
        title = { Text(hud.telemetry.craftName.ifBlank { "Paused" }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // Save points only in your own world.
                if (hud.canRewind) MenuRow("Save point", hud.savePoint?.let { "Last at $it" }) {
                    rewind.onSavePoint(); onClose()
                }
                if (hud.canRewind) MenuRow("Load save point", enabled = hud.loadReady) {
                    confirm = "load"
                }
                if (hud.canRewind) MenuRow("Revert to launch", enabled = hud.revertReady) {
                    confirm = "revert"
                }
                if (onAssembly != null) MenuRow("Vehicle assembly", if (hud.hosting) "Removes this vehicle and ends the game for everyone" else "Removes this vehicle from the game") {
                    onClose(); onAssembly()
                }
                // A career has its bests in the Program.
                if (hud.logbook != null && hud.career == null) MenuRow("Logbook") { onClose(); hud.logbookOpen = true }
                MenuRow("Settings") { onClose(); onSettings() }
                MenuRow("Leave", if (hud.hosting) "Ends the game for everyone" else null) { onClose(); onExit() }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onClose) { Text(hud.going.keep) } },
    )
}

@Composable
private fun MenuRow(title: String, detail: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.CornerTight))
            .padFocus()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = if (enabled) Color.White else Color.White.alpha(ApogeeAlpha.BORDER))
        if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(if (enabled) ApogeeAlpha.SUBTITLE else ApogeeAlpha.BORDER))
    }
}

/** What the SAS button and its picker do. */
class SasActions(
    val onToggle: () -> Unit,
    val onMode: (com.rm.apogee.core.world.SasMode) -> Unit,
    val targetChoices: () -> List<com.rm.apogee.game.GameSession.TargetChoice>,
    val onTarget: (Long) -> Unit,
    /** With the thrusters armed, the stick slides (true) or turns. */
    val onStickMode: (Boolean) -> Unit = {},
    /** Hold a plane's height and heading, or stop. */
    val onCruise: (Boolean) -> Unit = {},
    /** The stick read by the screen (true) or by the craft's nose. */
    val onSteering: (Boolean) -> Unit = {},
    /** The auto-land on or off, for something that flies on the air. */
    val onLand: (Boolean) -> Unit = {},
)

/** Roll, stability assist and the attitude stick, as one block. */
@Composable
private fun AttitudeCluster(
    hud: HudState,
    onAttitude: (pitch: Float, yaw: Float) -> Unit,
    onRoll: (Float) -> Unit,
    sas: SasActions,
    stickSize: Dp,
    modifier: Modifier = Modifier,
    /** The stick and roll buttons, or only SAS and what the stick does, with a controller flying. */
    touchStick: Boolean = true,
    /** Short of width, so what the stick does is set smaller once there are three choices. */
    tight: Boolean = false,
) {
    // Sliding on the thrusters, the roll buttons become down and up instead.
    val sliding = hud.rcsArmed && hud.rcsSlide
    val deaf = hud.power?.outOfTouch
    Column(modifier.alpha(if (deaf != null) OUT_OF_TOUCH_ALPHA else 1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (touchStick) HoldButton(if (sliding) "▼" else "↺", { held -> onRoll(if (held) -1f else 0f) }, size = 40.dp)
            // SAS sits with the attitude controls since it holds an attitude for you. Faded while
            // lightning has it out.
            Box(Modifier.alpha(if ((hud.power?.stunned ?: 0f) > 0f && deaf == null) OUT_OF_TOUCH_ALPHA else 1f)) {
            com.rm.apogee.ui.components.SasButton(
                enabled = hud.sasEnabled,
                mode = hud.telemetry.sasMode,
                expanded = hud.sasPickerOpen,
                onToggle = sas.onToggle,
                onExpand = { hud.sasPickerOpen = it },
                onMode = sas.onMode,
                targetChoices = sas.targetChoices,
                currentTarget = hud.telemetry.targetName,
                onTarget = sas.onTarget,
                canCruise = hud.canCruise,
                cruising = hud.power?.cruising == true,
                onCruise = sas.onCruise,
                keeping = hud.power?.keeping == true,
                canLand = hud.canLand,
                landing = hud.autoLanding && hud.canLand,
                onLand = sas.onLand,
                focusFirst = hud.padActive || hud.keyboardFirst,
            )
            }
            if (touchStick) HoldButton(if (sliding) "▲" else "↻", { held -> onRoll(if (held) 1f else 0f) }, size = 40.dp)
        }
        Spacer(Modifier.height(8.dp))
        if (touchStick) {
            Box(contentAlignment = Alignment.Center) {
                AttitudeStick(onChange = onAttitude, size = stickSize)
                // Why it does nothing, written across it.
                if (deaf != null) {
                    OutlinedText(deaf, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = ApogeeColors.Danger)
                }
            }
        } else if (deaf != null) {
            OutlinedText(deaf, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = ApogeeColors.Danger)
        }
        // What the stick does, right under it.
        Spacer(Modifier.height(8.dp))
        StickModeChip(sliding, hud.steerByScreen, hud.rcsArmed, sas.onStickMode, sas.onSteering, small = tight && hud.rcsArmed)
    }
}

/**
 * NOSE | SCREEN, and SLIDE with the thrusters armed. NOSE works the craft's own controls, SCREEN
 * points where you see you want to go, and SLIDE moves the craft on its thrusters.
 */
@Composable
private fun StickModeChip(
    sliding: Boolean,
    byScreen: Boolean,
    canSlide: Boolean,
    onStickMode: (Boolean) -> Unit,
    onSteering: (Boolean) -> Unit,
    small: Boolean = false,
) {
    Row(
        Modifier
            .seeThrough(RoundedCornerShape(Dimens.CornerActionBar)),
    ) {
        val choices = buildList {
            add("NOSE"); add("SCREEN")
            if (canSlide) add("SLIDE")
        }
        for (label in choices) {
            val chosen = when (label) {
                "SLIDE" -> sliding
                "SCREEN" -> !sliding && byScreen
                else -> !sliding && !byScreen
            }
            val style = MaterialTheme.typography.labelMedium.let { if (small) it.copy(fontSize = 10.sp, letterSpacing = 0.sp) else it }
            val modifier = Modifier
                .clip(RoundedCornerShape(Dimens.CornerActionBar))
                .background(if (chosen) ApogeeColors.Accent.alpha(0.85f) else Color.Transparent)
                .clickable {
                    when (label) {
                        "SLIDE" -> onStickMode(true)
                        else -> { onStickMode(false); onSteering(label == "SCREEN") }
                    }
                }
                .padding(horizontal = if (small) 5.dp else 12.dp, vertical = 6.dp)
            if (chosen) Text(label, modifier, color = Color(0xFF1A1030), style = style, fontWeight = FontWeight.Bold, maxLines = 1)
            else OutlinedText(label, modifier, color = Color.White, style = style, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
private fun DebugOverlay(hud: HudState, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(Dimens.CornerSmall))
            .background(Color.Black.alpha(ApogeeAlpha.SCRIM))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.End,
    ) {
        Text("frame %5.2f ms".format(hud.frameTimeMillis), style = TelemetryTextStyle)
        Text("build %5.3f ms".format(hud.frameBuildMillis), style = TelemetryTextStyle)
        Text("tick  %d".format(hud.simTick), style = TelemetryTextStyle)
        Text("parts %d".format(hud.drawnItems), style = TelemetryTextStyle)
        Text("voices %d".format(hud.voices), style = TelemetryTextStyle)
    }
}

@Composable
private fun ConnectionProblem(message: String, padActive: Boolean, onExit: () -> Unit, onPassword: ((String) -> Unit)? = null, sentOut: Boolean = false) {
    var password by remember { mutableStateOf("") }
    val focus = com.rm.apogee.ui.components.rememberCardFocus(padActive)
    // The first button that can be pressed.
    val canJoin = onPassword != null && password.isNotEmpty()
    Box(Modifier.fillMaxSize().then(focus.card), contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(Dimens.CornerPanel),
            color = Color.Black.alpha(ApogeeAlpha.SCRIM_HEAVY),
        ) {
            Column(
                Modifier.widthIn(max = Dimens.MenuContentMaxWidth + 48.dp).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (sentOut) "Sent out of the game" else "Could not join",
                    style = MaterialTheme.typography.titleMedium,
                    color = ApogeeColors.Danger,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.alpha(ApogeeAlpha.BODY),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                if (onPassword != null) {
                    androidx.compose.material3.OutlinedTextField(
                        value = password,
                        onValueChange = { password = it.take(32) },
                        modifier = Modifier.typing(),
                        singleLine = true,
                        placeholder = { Text("Password", color = Color.White.alpha(ApogeeAlpha.SUBTITLE)) },
                    )
                    Spacer(Modifier.height(12.dp))
                    ApogeeButton("Join", { onPassword(password) }, if (canJoin) focus.first else Modifier, enabled = canJoin)
                    Spacer(Modifier.height(8.dp))
                }
                ApogeeButton("Back", onExit, if (canJoin) Modifier else focus.first)
            }
        }
    }
}

/** The link to the game has gone: trying to get back in, or given up, and a way out. */
@Composable
private fun LinkLost(gaveUp: Boolean, hostMaybeGone: Boolean, padActive: Boolean, onExit: () -> Unit) {
    val focus = com.rm.apogee.ui.components.rememberCardFocus(padActive)
    Box(Modifier.fillMaxSize().then(focus.card), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(Dimens.CornerPanel), color = Color.Black.alpha(ApogeeAlpha.SCRIM_HEAVY)) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Lost the game", style = MaterialTheme.typography.titleMedium, color = ApogeeColors.Caution)
                Spacer(Modifier.height(8.dp))
                Text(
                    when {
                        gaveUp -> "Couldn't get back in"
                        hostMaybeGone -> "The host may have closed the game. Waiting for it to come back…"
                        else -> "Trying to get back in…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.alpha(ApogeeAlpha.BODY),
                )
                Spacer(Modifier.height(16.dp))
                ApogeeButton("Leave", onExit, focus.first)
            }
        }
    }
}

private val THROTTLE_HEIGHT = 140.dp

/** What's above and below the throttle's slider, and the shortest the slider gets. */
private val THROTTLE_ENDS = 114.dp
private val THROTTLE_SHORTEST = 60.dp

/** Up from the bottom edge to the corner groups, and the space round the status chips. */
private val CORNER_BOTTOM = 12.dp
private val CHIPS_CLEAR = 10.dp

/** The gap between [count] buttons along the top, [across] in all, and how many rows they take. */
private fun buttonRows(count: Int, across: Dp, cutouts: List<androidx.compose.ui.geometry.Rect>, leftInset: Int, density: androidx.compose.ui.unit.Density): Pair<Dp, Int> = with(density) {
    val size = Dimens.HudIconSize.roundToPx()
    val widths = IntArray(count) { size }
    val holes = cutouts.map { it.translate(-leftInset - 12.dp.toPx(), -6.dp.toPx()) }
    fun rows(gap: Dp): Int {
        val rowGap = com.rm.apogee.ui.components.CUTOUT_ROW_GAP.roundToPx()
        return com.rm.apogee.ui.components.stepRound(widths, size, gap.roundToPx(), rowGap, across.roundToPx(), holes).last().y / (size + rowGap) + 1
    }
    val gap = BUTTON_GAPS.firstOrNull { rows(it) == 1 } ?: Dimens.HudGroupGap
    gap to rows(gap)
}

/** How far apart the top buttons go, widest first. */
private val BUTTON_GAPS = listOf(Dimens.HudGroupGap, 7.dp, 4.dp)

/** One press of the throttle's + or -. */
private const val THROTTLE_STEP = 0.01f

/** At or below this the throttle is off: the bottom of the track, and a little above it. */
private const val THROTTLE_SNAP = 0.07f

/** How faded the throttle and stick are while nothing sent to the craft is getting heard. */
private const val OUT_OF_TOUCH_ALPHA = 0.35f

/** A lightning strike's flash, in ms, and how many times the instruments blink in it. */
private const val STRIKE_MS = 600
private const val STRIKE_FLICKERS = 9f
private val STICK_SIZE = 132.dp

/** How far the stick sits in from its corner, past the margin. Any closer and it's awkward to reach. */
private val STICK_INSET = 40.dp

/** How tall a status chip's detail can grow in landscape before it scrolls, clear of the stage button. */
private val LANDSCAPE_DETAIL_HEIGHT = 150.dp

/** Numbers per line on the flight strip. */
private const val STRIP_PER_LINE = 5

/** The buttons there are room for beside the strip, and the narrowest the craft's name is worth showing. */
private const val TOP_BUTTONS = 5
private val NAME_NARROWEST = 40.dp

/** What the strip gives up between its numbers when squeezed, and about how wide a prompt gets. */
private val STRIP_SQUEEZE = 12.dp
private val PROMPT_WIDE = 346.dp

/** The strip's space above and inside, and the height of one of its lines. */
private val STRIP_EDGES = 11.dp
private val STRIP_LINE = 32.dp

/** The strip and the chips, as a row under the buttons. */
private val STRIP_ROW = 80.dp

/** What's round the stick in its cluster, the smallest it gets, and what's left above it on a low screen. */
private val STICK_ENDS = 86.dp
private val STICK_SMALLEST = 88.dp
private val PROMPT_ROOM = 60.dp
private val NAVBALL_ROOM = 78.dp
private val NARROW_SQUARE = 440.dp

/** Under this height in metres, a rover's readouts are a car's. Higher, height and climb matter. */
private const val DRIVING_HEIGHT = 20.0

/** Where the prompts start: under the buttons, strip and chips in portrait, the top row in landscape. */
private val PORTRAIT_PROMPT_TOP = 150.dp
private val LANDSCAPE_PROMPT_TOP = 58.dp

/** Switches per rail column before a second one. Portrait has more height. */
private const val PORTRAIT_RAIL_PER_COLUMN = 6
private const val LANDSCAPE_RAIL_PER_COLUMN = 4
private const val RAIL_SHORTEST = 3

/** How often the idle fade is checked, and how fast the controls come back, in ms. */
private const val FADE_POLL_MS = 200L
private const val FADE_BACK_MS = 150

private val PORTRAIT_STICK_INSET = 14.dp

/** Keeps the stick [inset] in from its side edge (left in left-hand mode) and up from the bottom. */
private fun Modifier.cornerInset(leftHand: Boolean, inset: Dp): Modifier =
    padding(start = if (leftHand) inset else 0.dp, end = if (leftHand) 0.dp else inset, bottom = inset * 0.5f)
private val NAVBALL_SIZE = 112.dp

/** Room for a burn in flight, with its buttons. */
private val BURN_CHIP_WIDE = 270.dp

/** That chip with its longest numbers. */
private val BURN_CHIP_WIDEST = 290.dp

/** In from the side of the screen to the throttle's inner edge. */
private val THROTTLE_REACH = 60.dp

/** That chip's height, and how much of it is words. */
private val BURN_CHIP_HIGH = 13.dp
private val BURN_CHIP_WORDS = 34.dp

/** The same for the map's layers under a folded burn, with the gap over them. */
private val LAYERS_ENDS = 18.dp
private val LAYERS_WORDS = 16.dp

/** The controls the map's burn planner takes the place of on a nearly square screen. */
private val UNDER_PLANNER = setOf(
    Control.THROTTLE, Control.STAGE, Control.SAS, Control.BRAKES, Control.RCS, Control.GEAR,
)

/** Up to this many times as wide as it is high, a landscape screen is nearly square. */
private const val SQUARE_SHAPE = 1.3f

/** Under this wide in landscape, the bottom controls draw in. */
private val TIGHT_WIDTH = 600.dp
private val TIGHT_NAVBALL_SIZE = 96.dp

// Portrait has height to spare, so the throttle's longer there, and finer.
private val PORTRAIT_THROTTLE_HEIGHT = 150.dp
private val PORTRAIT_STICK_SIZE = 122.dp
private val PORTRAIT_NAVBALL_SIZE = 100.dp

/** On a narrow phone a smaller navball still fits between the switches and the stick. */
private val NARROW_WIDTH = 400.dp
private val NARROW_NAVBALL_SIZE = 84.dp


/** What happened to a craft that's gone, and where to go from here. */
@Composable
private fun CrashCard(
    hud: HudState,
    report: String,
    rewind: RewindActions,
    onLeave: () -> Unit,
    /** Room for all the buttons in one row, else they go two to a row. */
    wide: Boolean,
    modifier: Modifier = Modifier,
) {
    val lost = hud.telemetry.lost
    val crewLost = hud.crewLost
    var confirm by remember { mutableStateOf<CrashAction?>(null) }
    confirm?.let { asking ->
        RewindConfirm(hud, asking == CrashAction.LOAD, "Cancel", rewind, onDone = { confirm = null }, onKeep = { confirm = null })
    }
    val actions = CrashAction.of(hud)
    val rows = actions.chunked(if (wide) actions.size else 2)
    val focus = com.rm.apogee.ui.components.rememberCardFocus(hud.padActive)
    Surface(
        shape = RoundedCornerShape(Dimens.CornerPanel),
        color = ApogeeColors.Surface.alpha(0.88f),
        modifier = modifier.then(focus.card).padding(horizontal = 12.dp).width(if (rows.size > 1 || actions.size < 3) CRASH_NARROW else CRASH_WIDE),
    ) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "${hud.telemetry.craftName.ifEmpty { "The craft" }} was lost",
                style = MaterialTheme.typography.titleMedium,
                color = ApogeeColors.Danger,
                fontWeight = FontWeight.SemiBold,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                report + when (lost) { 0 -> ""; 1 -> " · 1 part lost"; else -> " · $lost parts lost" },
                style = MaterialTheme.typography.bodyMedium, color = Color.White.alpha(ApogeeAlpha.BODY),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            // Who went with it.
            if (crewLost.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    crewLost.joinToString(" · ") + if (crewLost.size == 1) " was lost with it" else " were lost with it",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ApogeeColors.Danger,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            for (row in rows) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (action in row) {
                        CrashButton(
                            action.label,
                            Modifier.weight(1f).then(if (action == actions.first()) focus.first else Modifier),
                        ) {
                            when (action) {
                                CrashAction.REVERT, CrashAction.LOAD -> confirm = action
                                CrashAction.RESTART -> rewind.onRestart()
                                // Opens the craft list at the top.
                                CrashAction.FLY_ANOTHER -> hud.craftListOpen = true
                                CrashAction.LEAVE -> onLeave()
                            }
                        }
                    }
                }
            }
        }
    }
}

/** [ApogeeButton], but low enough for two rows of them to leave the wreck in view. */
@Composable
private fun CrashButton(label: String, modifier: Modifier, onClick: () -> Unit) {
    androidx.compose.material3.Button(
        onClick = { com.rm.apogee.audio.Sounds.click(); onClick() },
        modifier = modifier.heightIn(min = 44.dp).padFocus(RoundedCornerShape(50)),
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
            containerColor = ApogeeColors.Accent.alpha(ApogeeAlpha.CONTROL_FILL),
            contentColor = Color.White,
        ),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** The screen width that takes every crash button in one row, and the card's width with one row and with two. */
private val CRASH_ONE_ROW = 640.dp
private val CRASH_WIDE = 600.dp
private val CRASH_NARROW = 440.dp

/** The worlds' names next to their marks on the map, placed afresh ten times a second. */
@Composable
private fun MapNames(labels: (Float, Float, Float) -> List<com.rm.apogee.game.GameSession.MapLabel>, onSelect: (String) -> Unit) {
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    var size by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var shown by remember { mutableStateOf(emptyList<com.rm.apogee.game.GameSession.MapLabel>()) }
    LaunchedEffect(size) {
        // Every frame, so they stay on what they mark as the view turns.
        while (true) {
            androidx.compose.runtime.withFrameNanos { }
            if (size.width > 0) shown = labels(size.width.toFloat(), size.height.toFloat(), density)
        }
    }
    Box(Modifier.fillMaxSize().onSizeChanged { size = it }) {
        MapIcons(shown)
        for (label in shown) {
            if (label.selectionRadius > 0f) {
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                    drawCircle(ApogeeColors.Accent, label.selectionRadius,
                        androidx.compose.ui.geometry.Offset(label.x, label.y),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
                }
                continue
            }
            val pick = if (label.selectionKey.isNotEmpty()) Modifier.clickable { onSelect(label.selectionKey) } else Modifier
            // Whose it is, beside another player's craft or base, in their colour.
            if (label.icon != null) {
                if (label.name.isNotEmpty()) Text(
                    label.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = label.colour?.let { Color(it[0], it[1], it[2]) } ?: Color.White,
                    maxLines = 1,
                    modifier = Modifier
                        .offset { androidx.compose.ui.unit.IntOffset(label.x.toInt() + 12, label.y.toInt() - 8) }
                        .background(Color.Black.alpha(0.55f), RoundedCornerShape(4.dp))
                        .then(pick).padding(horizontal = 4.dp, vertical = 6.dp),
                )
                continue
            }
            if (label.place) {
                // A found place is just a dot, its name in the Program. One still to find is a ring.
                val found = label.name != "?"
                Box(
                    Modifier
                        .offset { androidx.compose.ui.unit.IntOffset(label.x.toInt(), label.y.toInt()) }
                        .offset(-PLACE_DOT / 2, -PLACE_DOT / 2)
                        .size(PLACE_DOT)
                        .then(pick)
                        .background(Color.Black.alpha(0.6f), androidx.compose.foundation.shape.CircleShape)
                        .padding(1.dp)
                        .then(
                            if (found) Modifier.background(ApogeeColors.Accent, androidx.compose.foundation.shape.CircleShape)
                            else Modifier.border(1.5.dp, ApogeeColors.Accent, androidx.compose.foundation.shape.CircleShape),
                        ),
                )
                continue
            }
            label.mark?.let { mark ->
                MarkTag(label) { onSelect(label.selectionKey) }
                continue
            }
            Text(
                label.name.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.alpha(ApogeeAlpha.BODY),
                maxLines = 1,
                modifier = Modifier.offset { androidx.compose.ui.unit.IntOffset(label.x.toInt() + 10, label.y.toInt() - 20) }.then(pick).padding(vertical = 6.dp),
            )
        }
    }
}

/** The map's icons, one size on the screen wherever they are: worlds, the craft, bases and marks. */
@Composable
private fun MapIcons(labels: List<com.rm.apogee.game.GameSession.MapLabel>) {
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
        val r = MAP_ICON.toPx() / 2
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.6.dp.toPx())
        val shadow = Color.Black.alpha(0.55f)
        for (label in labels) {
            val kind = label.icon ?: continue
            val rgb = label.colour ?: floatArrayOf(1f, 1f, 1f)
            val colour = Color(rgb[0], rgb[1], rgb[2])
            val c = androidx.compose.ui.geometry.Offset(label.x, label.y)
            fun poly(vararg p: Pair<Float, Float>, fill: Boolean) {
                val path = androidx.compose.ui.graphics.Path().apply {
                    moveTo(c.x + p[0].first * r, c.y + p[0].second * r)
                    for (q in p.drop(1)) lineTo(c.x + q.first * r, c.y + q.second * r)
                    close()
                }
                drawPath(path, shadow, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke.width + 2.dp.toPx()))
                if (fill) drawPath(path, colour) else drawPath(path, colour, style = stroke)
            }
            when (kind) {
                com.rm.apogee.game.GameSession.IconKind.WORLD -> { drawCircle(shadow, r * 0.8f + 1.dp.toPx(), c); drawCircle(colour, r * 0.8f, c, style = stroke) }
                com.rm.apogee.game.GameSession.IconKind.GHOST -> drawCircle(colour, r * 1.1f, c, style = stroke)
                com.rm.apogee.game.GameSession.IconKind.STAR -> { drawCircle(shadow, r * 0.75f + 1.dp.toPx(), c); drawCircle(colour, r * 0.75f, c) }
                com.rm.apogee.game.GameSession.IconKind.OTHER -> rotate(label.angle, c) { poly(0.7f to 0f, -0.5f to -0.5f, -0.5f to 0.5f, fill = false) }
                com.rm.apogee.game.GameSession.IconKind.TARGET -> {
                    rotate(label.angle, c) { poly(0.9f to 0f, -0.6f to -0.65f, -0.3f to 0f, -0.6f to 0.65f, fill = false) }
                    drawCircle(colour, r * 1.15f, c, style = stroke)
                }
                com.rm.apogee.game.GameSession.IconKind.STATION -> poly(0f to -0.8f, 0.7f to 0.6f, -0.7f to 0.6f, fill = false)
                com.rm.apogee.game.GameSession.IconKind.BASE -> poly(-0.65f to -0.65f, 0.65f to -0.65f, 0.65f to 0.65f, -0.65f to 0.65f, fill = true)
                com.rm.apogee.game.GameSession.IconKind.FLAG -> poly(-0.5f to -0.8f, 0.7f to -0.45f, -0.5f to -0.1f, fill = true)
                com.rm.apogee.game.GameSession.IconKind.CRAFT -> {
                    // A chevron pointing the way it's going.
                    rotate(label.angle, c) { poly(1f to 0f, -0.7f to -0.75f, -0.35f to 0f, -0.7f to 0.75f, fill = true) }
                }
                com.rm.apogee.game.GameSession.IconKind.HURRICANE -> {
                    // An eye with two arms trailing its turn, mirrored in the south.
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(c.x, c.y - 0.35f * r); quadraticTo(c.x + 0.7f * r, c.y - 0.75f * r, c.x + 0.95f * r, c.y + 0.05f * r)
                        moveTo(c.x, c.y + 0.35f * r); quadraticTo(c.x - 0.7f * r, c.y + 0.75f * r, c.x - 0.95f * r, c.y - 0.05f * r)
                    }
                    scale(if (label.mirrored) -1f else 1f, 1f, c) {
                        drawPath(path, shadow, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke.width + 2.dp.toPx()))
                        drawCircle(shadow, r * 0.35f, c, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke.width + 2.dp.toPx()))
                        drawPath(path, colour, style = stroke)
                        drawCircle(colour, r * 0.35f, c, style = stroke)
                    }
                }
                com.rm.apogee.game.GameSession.IconKind.TSUNAMI -> {
                    // A wave curling over, on a line of sea.
                    val g = com.rm.apogee.game.GameSession.TSUNAMI_GLYPH
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(c.x + g[0] * r, c.y + g[1] * r)
                        for (k in 1 until g.size / 2) lineTo(c.x + g[2 * k] * r, c.y + g[2 * k + 1] * r)
                        moveTo(c.x - 0.95f * r, c.y + 0.75f * r); lineTo(c.x + 0.95f * r, c.y + 0.75f * r)
                    }
                    val round = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke.width, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
                    drawPath(path, shadow, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke.width + 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                    drawPath(path, colour, style = round)
                }
                com.rm.apogee.game.GameSession.IconKind.QUAKE -> {
                    // A trace jumping up and down.
                    val g = com.rm.apogee.game.GameSession.QUAKE_GLYPH
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(c.x + g[0] * r, c.y + g[1] * r)
                        for (k in 1 until g.size / 2) lineTo(c.x + g[2 * k] * r, c.y + g[2 * k + 1] * r)
                    }
                    val round = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke.width, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
                    drawPath(path, shadow, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke.width + 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                    drawPath(path, colour, style = round)
                }
                com.rm.apogee.game.GameSession.IconKind.DUST -> {
                    // Streaks of blowing sand, along the way a haboob is going.
                    val g = com.rm.apogee.game.GameSession.DUST_GLYPH
                    rotate(label.angle, c) {
                        for (pass in 0..1) for (k in 0 until g.size / 4) {
                            val a = androidx.compose.ui.geometry.Offset(c.x + g[4 * k] * r, c.y + g[4 * k + 1] * r)
                            val b = androidx.compose.ui.geometry.Offset(c.x + g[4 * k + 2] * r, c.y + g[4 * k + 3] * r)
                            if (pass == 0) drawLine(shadow, a, b, strokeWidth = stroke.width + 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                            else drawLine(colour, a, b, strokeWidth = stroke.width, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                        }
                    }
                }
                com.rm.apogee.game.GameSession.IconKind.BLIZZARD -> {
                    // A snowflake, upright.
                    val g = com.rm.apogee.game.GameSession.BLIZZARD_GLYPH
                    for (pass in 0..1) for (k in 0 until g.size / 4) {
                        val a = androidx.compose.ui.geometry.Offset(c.x + g[4 * k] * r, c.y + g[4 * k + 1] * r)
                        val b = androidx.compose.ui.geometry.Offset(c.x + g[4 * k + 2] * r, c.y + g[4 * k + 3] * r)
                        if (pass == 0) drawLine(shadow, a, b, strokeWidth = stroke.width + 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                        else drawLine(colour, a, b, strokeWidth = stroke.width, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                    }
                }
                com.rm.apogee.game.GameSession.IconKind.ASH -> {
                    // A cone with ash rising off it.
                    val g = com.rm.apogee.game.GameSession.ASH_GLYPH
                    for (pass in 0..1) for (k in 0 until g.size / 4) {
                        val a = androidx.compose.ui.geometry.Offset(c.x + g[4 * k] * r, c.y + g[4 * k + 1] * r)
                        val b = androidx.compose.ui.geometry.Offset(c.x + g[4 * k + 2] * r, c.y + g[4 * k + 3] * r)
                        if (pass == 0) drawLine(shadow, a, b, strokeWidth = stroke.width + 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                        else drawLine(colour, a, b, strokeWidth = stroke.width, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                    }
                }
                com.rm.apogee.game.GameSession.IconKind.TORNADO -> {
                    // Bars narrowing down to the ground.
                    val g = com.rm.apogee.game.GameSession.TORNADO_GLYPH
                    for (pass in 0..1) for (k in 0 until g.size / 4) {
                        val a = androidx.compose.ui.geometry.Offset(c.x + g[4 * k] * r, c.y + g[4 * k + 1] * r)
                        val b = androidx.compose.ui.geometry.Offset(c.x + g[4 * k + 2] * r, c.y + g[4 * k + 3] * r)
                        if (pass == 0) drawLine(shadow, a, b, strokeWidth = stroke.width + 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                        else drawLine(colour, a, b, strokeWidth = stroke.width, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                    }
                }
                com.rm.apogee.game.GameSession.IconKind.MARK -> when (label.mark?.kind) {
                    com.rm.apogee.game.MarkKind.AP -> poly(0f to -0.75f, 0.7f to 0.5f, -0.7f to 0.5f, fill = true)
                    com.rm.apogee.game.MarkKind.PE -> poly(0f to 0.75f, 0.7f to -0.5f, -0.7f to -0.5f, fill = true)
                    com.rm.apogee.game.MarkKind.BURN -> { drawCircle(shadow, r * 0.7f + 1.dp.toPx(), c, style = stroke); drawCircle(colour, r * 0.7f, c, style = stroke); drawCircle(colour, r * 0.25f, c) }
                    com.rm.apogee.game.MarkKind.AN, com.rm.apogee.game.MarkKind.DN -> poly(0f to -0.7f, 0.7f to 0f, 0f to 0.7f, -0.7f to 0f, fill = false)
                    else -> poly(0f to -0.7f, 0.7f to 0f, 0f to 0.7f, -0.7f to 0f, fill = true)
                }
            }
        }
    }
}

/** How big a map icon is on screen. */
private val MAP_ICON = 14.dp

/** Path event labels select the same card as their markers. */
@Composable
private fun MarkTag(label: com.rm.apogee.game.GameSession.MapLabel, onSelect: () -> Unit) {
    val rgb = com.rm.apogee.game.GameSession.markColour(label.mark!!.kind)
    Text(label.name, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
        color = Color(rgb[0], rgb[1], rgb[2]), maxLines = 1,
        modifier = Modifier.offset { androidx.compose.ui.unit.IntOffset(label.x.toInt() + 10, label.y.toInt() - 20) }
            .clickable(onClick = onSelect).padding(vertical = 6.dp))
}

/** How big a found place's dot is on the map. */
private val PLACE_DOT = 8.dp

/** On the map, steps to the next thing to look at, and shows its name for a moment. */
@Composable
private fun FocusButton(focus: String, onNext: () -> Unit, size: androidx.compose.ui.unit.Dp) {
    var shownFor by remember { mutableStateOf<String?>(null) }
    var tapped by remember { mutableStateOf(0) }
    LaunchedEffect(tapped) {
        if (tapped == 0) return@LaunchedEffect
        shownFor = focus
        kotlinx.coroutines.delay(1_500)
        shownFor = null
    }
    LaunchedEffect(focus) { if (shownFor != null) shownFor = focus }
    Box(Modifier.size(size)) {
        RoundHudButton(onClick = { onNext(); tapped++ }, size = size) {
            OutlinedIcon(androidx.compose.material.icons.Icons.Filled.CenterFocusStrong, contentDescription = "Look at the next")
        }
        shownFor?.let { shown ->
            OutlinedText(
                shown,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                softWrap = false,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .wrapContentSize(unbounded = true)
                    .offset(y = 26.dp)
                    .seeThrough(RoundedCornerShape(Dimens.CornerSmall), backing = SeeThrough.READING)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

/** Steps to the next camera mode and shows its name for a moment. */
@Composable
private fun CameraButton(mode: com.rm.apogee.game.CameraMode, onNext: () -> Unit, size: androidx.compose.ui.unit.Dp) {
    var shownFor by remember { mutableStateOf<com.rm.apogee.game.CameraMode?>(null) }
    var first by remember { mutableStateOf(true) }
    LaunchedEffect(mode) {
        if (first) { first = false; return@LaunchedEffect }
        shownFor = mode
        kotlinx.coroutines.delay(1_500)
        shownFor = null
    }
    // The button's own size whatever the name, so its neighbours stay put.
    Box(Modifier.size(size)) {
        RoundHudButton(onClick = onNext, size = size) {
            OutlinedIcon(Icons.Filled.Videocam, contentDescription = "Camera: ${mode.label}")
        }
        shownFor?.let { shown ->
            OutlinedText(
                shown.label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                softWrap = false,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .wrapContentSize(unbounded = true)
                    .offset(y = 26.dp)
                    .seeThrough(RoundedCornerShape(Dimens.CornerSmall), backing = SeeThrough.READING)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}
