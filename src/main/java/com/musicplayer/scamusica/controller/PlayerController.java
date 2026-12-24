package com.musicplayer.scamusica.controller;

import com.musicplayer.scamusica.manager.LanguageManager;
import com.musicplayer.scamusica.model.Ad;
import com.musicplayer.scamusica.model.PlaylistSequence;
import com.musicplayer.scamusica.model.PlaylistTrack;
import com.musicplayer.scamusica.model.VolumeSchedule;
import com.musicplayer.scamusica.model.VolumeSettings;
import com.musicplayer.scamusica.model.CrossfadeSettings;
import com.musicplayer.scamusica.service.*;
import com.musicplayer.scamusica.ui.*;

import com.musicplayer.scamusica.util.AppLogger;
import com.musicplayer.scamusica.util.CryptoUtil;
import com.musicplayer.scamusica.util.PlaybackHistoryLogger;
import com.musicplayer.scamusica.util.VlcHelper;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.geometry.Pos;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import org.kordamp.ikonli.javafx.FontIcon;

import uk.co.caprica.vlcj.player.base.MediaPlayer;
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter;
import uk.co.caprica.vlcj.factory.MediaPlayerFactory;
import uk.co.caprica.vlcj.player.component.AudioPlayerComponent;

import javax.crypto.CipherInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.prefs.Preferences;
import java.util.stream.Collectors;
import javafx.scene.Node;

import com.musicplayer.scamusica.util.OfflineCache;

public class PlayerController extends Application {
    public static final String SONGS_DIR = System.getProperty("user.home") + File.separator + ".scamusica" + File.separator + "songs";

    private Label globalAlbumHeading;
    private Label globalTitleLabel;

    private Slider globalProgressSlider;
    private HBox globalControlsWrapper;
    private HBox globalBottomBar;
    private Label globalLeftTime;
    private Label globalRightTime;
    private Label globalDownloadLabel;

    private volatile MediaPlayer vlcPlayer;
    private volatile AudioPlayerComponent vlcPlayerComponent;
    private volatile CrossfadeEngine crossfadeEngine;
    private volatile CrossfadeSettings currentCrossfadeSettings;
    private boolean vlcHandlersAttached = false;
    private boolean userPaused = false;
    private volatile boolean isResumingSongFromAd = false;

    private MediaPlayerEventAdapter currentVlcListener = null;
    private File currentTempFile = null;
    private Thread queueWorkerThread = null;

    private final List<String> playlistMaster = new ArrayList<>();
    private final javafx.collections.ObservableList<String> playlistViewItems = FXCollections.observableArrayList();
    private final String[] playlistCurrent = new String[1];

    private final PlayerSidebar sidebarUtil = new PlayerSidebar();
    private final PlayerHeader headerUtil = new PlayerHeader();
    private final PlayerDropdown dropdownUtil = new PlayerDropdown();
    private final PlayerControls controlsUtil = new PlayerControls();
    private final PlayerAlbum albumUtil = new PlayerAlbum();

    private VBox playlistDropdownCard;
    private HBox playlistPill;

    private String currentPlaylistName;

    public static final double DEFAULT_SAFE_VOLUME = 70.0;
    public static final double MAX_HEADROOM_FACTOR = 0.85;

    /**
     * Scales a 0-100 UI/admin volume percentage to a safe LibVLC output volume
     * with professional digital headroom (0.85 multiplier ≈ -2.5 dBFS),
     * preventing DAC inter-sample clipping and mixer preamp saturation.
     */
    public static int toSafeVlcVolume(int uiPercent) {
        int clamped = Math.max(0, Math.min(100, uiPercent));
        return (int) Math.round(clamped * MAX_HEADROOM_FACTOR);
    }

    private static final String PREF_VOLUME = "player_volume";
    private static final String PREF_RESUME_PLAYLIST = "resume_playlist";
    private static final String PREF_RESUME_TRACK_ID = "resume_track_id";
    private static final String PREF_RESUME_TIME = "resume_time";
    private final Preferences prefs = Preferences.userNodeForPackage(PlayerController.class);

    private final List<PlaylistTrack> playQueue = Collections.synchronizedList(new ArrayList<>());
    private int currentTrackIndex = 0;

    private volatile boolean isFirstTrackStarted = false;
    private int consecutiveErrorCount = 0;

    private ImageView albumImageView;
    private String currentAlbumImgUrl = null;
    private Image defaultAlbumImage;

    private final List<String> tempPlaylist = Arrays.asList(
            "Secuencias-Estilos-playlist",
            "Sequence 1",
            "Sequence 2",
            "Sequence 3",
            "Playlist Custom 1",
            "Playlist Custom 2",
            "Playlist Custom 3");

    private DownloadManager downloadManager;

    private final AtomicInteger totalDownloadedCounter = new AtomicInteger(0);

    private volatile int currentGenreTotalFiles = 0;
    private final AtomicInteger currentGenreDownloadedCount = new AtomicInteger(0);

    private final PlaylistApiService apiService = new PlaylistApiService();
    private volatile double currentFileProgressFraction = 0.0;

    private ScheduledExecutorService schedular;
    private BlockingQueue<Runnable> operationQueue = new LinkedBlockingQueue<>();
    private java.util.concurrent.ExecutorService asyncExecutor = java.util.concurrent.Executors.newFixedThreadPool(4,
            r -> {
                Thread t = new Thread(r, "PlayerController-Async");
                t.setDaemon(true);
                return t;
            });

    private java.util.concurrent.ScheduledExecutorService startupDelayer;
    private volatile boolean running = true;
    private List<Integer> lastServerIds = new ArrayList<>();
    private volatile String lastSequenceSignature = null;
    private List<Integer> currentDownloadSequence = new ArrayList<>();
    private java.util.Map<Integer, String> idToStyleMap = new java.util.HashMap<>();
    private List<PlaylistSequence> currentSequences = new ArrayList<>();
    private volatile boolean isSequenceFadeInPending = false;
    private volatile boolean isSequenceSwitching = false;
    private volatile String pendingSequenceAfterAd = null;

    private AdScheduler adScheduler;
    private AdPlayer adPlayer;
    private List<Ad> allAds = new ArrayList<>();

    private AudioCallbackHandler audioCallbackHandler;
    private LedVuMeter ledVuMeter;
    
    private VolumeSettings currentVolumeSettings;
    private Integer currentScheduleId = null;
    private int currentAdVolume = (int) DEFAULT_SAFE_VOLUME;
    private boolean isFirstVolumeApply = true;

    @Override
    public void start(Stage primaryStage) {
        migrateFromSequenceFolders();

        // === TEMP CLEANUP ===
        try {
            File tempDir = new File(System.getProperty("user.home")
                    + File.separator + ".scamusica"
                    + File.separator + "temp");
            if (tempDir.exists() && tempDir.isDirectory()) {
                File[] files = tempDir.listFiles((dir, name) -> name.startsWith("play_") && name.endsWith(".mp3"));
                if (files != null) {
                    for (File f : files) {
                        f.delete();
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // === NETWORK MONITOR START ===
        NetworkMonitor.getInstance().start();
        AppLogger.log("[APP] Player started");
        
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            AppLogger.log("[APP] JVM shutdown hook triggered - possible OOM or external kill");
            AppLogger.close();
        }));

        // Schedule non-critical services to start later to reduce startup contention
        startupDelayer = java.util.concurrent.Executors
                .newSingleThreadScheduledExecutor();
        startupDelayer.schedule(() -> MemoryWatchdog.getInstance().start(), 60, java.util.concurrent.TimeUnit.SECONDS);
        startupDelayer.schedule(() -> HeartbeatService.getInstance().start(), 30, java.util.concurrent.TimeUnit.SECONDS);
        startupDelayer.schedule(() -> LogSyncService.getInstance().start(), 30, java.util.concurrent.TimeUnit.SECONDS);

        VlcHelper.init();

        // Pre-fetch API data concurrently
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                apiService.prefetchAll();
            } catch (Exception ignored) {
            }
        });

        try {
            boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
            java.util.List<String> vlcArgs = new java.util.ArrayList<>(java.util.Arrays.asList(
                    "--no-video",
                    // ReplayGain with safe fallback for un-tagged tracks
                    "--audio-replay-gain-mode=track",
                    "--audio-replay-gain-peak-protection",
                    "--audio-replay-gain-preamp=-2.0",
                    "--audio-replay-gain-default=-2.5",
                    // Broadcast-grade peak limiter filter to prevent digital/mixer clipping
                    "--audio-filter=compressor",
                    "--compressor-rms-peak=0.0",
                    "--compressor-attack=1.5",
                    "--compressor-release=60.0",
                    "--compressor-threshold=-2.5",
                    "--compressor-ratio=12.0",
                    "--compressor-knee=1.5",
                    "--compressor-makeup-gain=0.0"
            ));
            if (isWindows) {
                // DirectSound provides independent per-player volume control on Windows without WASAPI/mmdevice volume spikes
                vlcArgs.add("--aout=directsound");
            }
            MediaPlayerFactory factory = new MediaPlayerFactory(vlcArgs.toArray(new String[0]));
            crossfadeEngine = new CrossfadeEngine(factory);
            vlcPlayer = crossfadeEngine.getActivePlayer();
            vlcPlayerComponent = crossfadeEngine.getActiveComponent();
            setupCrossfadeListener();
            // Initialize AdSystem only AFTER vlcPlayer is fully ready
            startupDelayer.schedule(this::initializeAdSystem, 5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable t) {
            AppLogger.log("[PlayerController] Failed to initialize VLC AudioPlayerComponent: " + t.getMessage());
            t.printStackTrace();
            Platform.runLater(() -> {
                Alert alert = new Alert(Alert.AlertType.ERROR);
                alert.setTitle("Scamusica - Audio Engine Error");
                alert.setHeaderText("Unable to initialize VLC Media Player engine");
                alert.setContentText("The audio engine failed to load: " + t.getMessage()
                        + "\n\nPlease ensure VLC is properly installed or contact support.");
                alert.show();
            });
        }

        Button headphonesButton = sidebarUtil.createIconButton("fas-headphones");
        List<Button> sidebarButtons = Arrays.asList(headphonesButton);
        sidebarUtil.addSidebarLogic(sidebarButtons, headphonesButton);
        VBox sidebarTop = sidebarUtil.createSidebarTop(headphonesButton);
        FontIcon settingsIcon = sidebarUtil.createSettingsIcon(primaryStage, () -> {
            shutdownApp();
        });
        VBox sidebar = sidebarUtil.createSidebar(sidebarTop, settingsIcon);

        HBox leftMeta = headerUtil.createLeftMeta();
        ImageView logoView = headerUtil.createLogoView(getClass());
        HBox rightMeta = headerUtil.createRightMeta();
        ComboBox<LangItem> languageBox = LanguageManager.createLanguageSelector();
        languageBox.getStyleClass().add("language-selector");
        rightMeta.getChildren().add(languageBox);
        BorderPane header = headerUtil.createHeader(leftMeta, logoView, rightMeta);

        globalAlbumHeading = albumUtil.createAlbumHeading();
        Label albumHeading = globalAlbumHeading;

        Label currentStyleLabel = new Label();
        currentStyleLabel.textProperty().bind(
                LanguageManager.createStringBinding("label.currentStyle"));

        currentStyleLabel.getStyleClass().add("section-heading-styles");

        ImageView img = albumUtil.createAlbumImage(getClass());
        albumImageView = img;
        defaultAlbumImage = img.getImage();
        albumUtil.applyClip(img);
        HBox songsBox = albumUtil.createSongsBox();

        VBox leftAlbumVBox = albumUtil.createLeftAlbumVBox(albumHeading, img, songsBox);
        leftAlbumVBox.getChildren().add(0, currentStyleLabel);

        MemoryWatchdog.getInstance().registerCleanupCallback(() -> {
            // Hint to JVM that large image buffers can be collected
            Platform.runLater(() -> {
                if (albumImageView != null && albumImageView.getImage() != null) {
                    albumImageView.getImage().cancel();
                }
            });
            idToStyleMap.clear();
            if (apiService != null) {
                apiService.clearCache();
            }
        });

        MemoryWatchdog.getInstance().registerPreRestartCallback(() -> {
            try {
                if (currentPlaylistName != null) {
                    prefs.put(PREF_RESUME_PLAYLIST, currentPlaylistName);
                }
                if (!playQueue.isEmpty() && currentTrackIndex < playQueue.size() && currentTrackIndex >= 0) {
                    prefs.putInt(PREF_RESUME_TRACK_ID, playQueue.get(currentTrackIndex).getId());
                } else {
                    prefs.remove(PREF_RESUME_TRACK_ID);
                }
                if (vlcPlayer != null) {
                    long time = 0;
                    try {
                        time = vlcPlayer.status().time();
                    } catch (Exception e) {
                    }
                    if (adPlayer != null && adPlayer.isPlayingAd()) {
                        time = adPlayer.getSavedSongTime();
                    }
                    prefs.putLong(PREF_RESUME_TIME, time);
                }
                prefs.flush();
                AppLogger.log("[PlayerController] Saved resume state: Playlist=" + currentPlaylistName + ", Time="
                        + prefs.getLong(PREF_RESUME_TIME, 0));
            } catch (Exception e) {
                AppLogger.log("[PlayerController] Error saving resume state: " + e.getMessage());
            }
        });

        recomputeGlobalCountAndUpdateUI(false);

        List<String> tempList;
        try {
            PlaylistApiService playlistApiService = apiService;
            
            try {
                currentVolumeSettings = playlistApiService.fetchVolumeSettings();
            } catch (Exception e) {
                AppLogger.log("[PlayerController] Failed to fetch volume settings on startup: " + e.getMessage());
            }

            try {
                currentCrossfadeSettings = playlistApiService.fetchCrossfadeSettings();
                if (currentCrossfadeSettings != null && crossfadeEngine != null) {
                    crossfadeEngine.setCrossfadeEnabled(currentCrossfadeSettings.isCrossfadeEnabled());
                    crossfadeEngine.setCrossfadeDuration(currentCrossfadeSettings.getCrossfadeDuration());
                    AppLogger.log("[PlayerController] Initialized crossfade settings: enabled="
                            + currentCrossfadeSettings.isCrossfadeEnabled()
                            + ", duration=" + currentCrossfadeSettings.getCrossfadeDuration() + "s");
                } else if (crossfadeEngine != null) {
                    crossfadeEngine.setCrossfadeEnabled(false);
                    crossfadeEngine.setCrossfadeDuration(CrossfadeSettings.DEFAULT_DURATION);
                }
            } catch (Exception e) {
                AppLogger.log("[PlayerController] Failed to fetch crossfade settings on startup: " + e.getMessage());
            }

            List<String> apiPlaylists = playlistApiService.fetchPlaylistTitles();
            if (apiPlaylists != null && !apiPlaylists.isEmpty()) {
                tempList = new ArrayList<>(apiPlaylists);
            } else {
                tempList = tempPlaylist;
                AppLogger.log("[PlayerController] API returned empty list, using fallback playlists.");
            }
        } catch (Exception e) {
            e.printStackTrace();
            AppLogger.log("[PlayerController] API failed, checking offline cache...");
            List<String> cached = OfflineCache.loadPlaylistTitles();
            if (!cached.isEmpty()) {
                tempList = cached;
                AppLogger.log("[PlayerController] Using cached playlists: " + cached.size());
            } else {
                tempList = tempPlaylist; // hardcoded fallback
                AppLogger.log("[PlayerController] No cache, using hardcoded fallback.");
            }
        }

        try {
            List<PlaylistSequence> apiSeqs = apiService.fetchPlaylistSequences();
            if (apiSeqs != null && !apiSeqs.isEmpty()) {
                currentSequences = new ArrayList<>(apiSeqs);
            }
        } catch (Exception ignored) {}
        dropdownUtil.setSequenceLookup(this::findSequenceByTitle);

        List<String> selectableTitles = getSelectableDropdownTitles();
        if (selectableTitles.isEmpty()) {
            selectableTitles = new ArrayList<>(tempList);
        }
        playlistMaster.addAll(selectableTitles);

        String initialTarget = resolveTargetSequenceTitle();
        playlistCurrent[0] = (initialTarget != null) ? initialTarget : playlistMaster.get(0);
        if (!playlistMaster.contains(playlistCurrent[0])) {
            playlistMaster.add(playlistCurrent[0]);
        }
        playlistViewItems.setAll(
                playlistMaster.stream()
                        .filter(s -> !s.equals(playlistCurrent[0]))
                        .collect(Collectors.toList()));

        playlistPill = dropdownUtil.createPlaylistPill(playlistCurrent[0]);
        dropdownUtil.updatePillVisual(playlistPill, playlistCurrent[0]);
        playlistDropdownCard = dropdownUtil.createDropdownCard(playlistViewItems, playlistCurrent, playlistMaster,
                playlistPill);

        HBox playlistHeaderBox = dropdownUtil.createPlaylistHeaderBox(playlistPill);

        // New Code
        Label sequencesLabel = new Label();
        sequencesLabel.textProperty().bind(
                LanguageManager.createStringBinding("label.sequencesTitle"));
        sequencesLabel.getStyleClass().add("section-heading-sequences");

        // New Code
        try {
            audioCallbackHandler = new AudioCallbackHandler();
        } catch (Exception e) {
            e.printStackTrace();
            audioCallbackHandler = null;
        }

        VBox rightColumn = new VBox(4);
        rightColumn.getChildren().addAll(sequencesLabel, playlistHeaderBox);

        HBox rightWrapper = new HBox(rightColumn);
        rightWrapper.setAlignment(Pos.TOP_RIGHT);

        globalTitleLabel = headerUtil.createPlayerTitle();
        Label titleCentered = globalTitleLabel;
        VBox centerContainer = headerUtil.createCenterContainer(titleCentered);
        HBox topRow = albumUtil.createTopRow(leftAlbumVBox, centerContainer, rightWrapper);

        Slider progressSlider = controlsUtil.createProgressSlider();
        globalProgressSlider = progressSlider;

        Label leftTime = controlsUtil.createTimeLabel(false);
        globalLeftTime = leftTime;
        Label rightTime = controlsUtil.createTimeLabel(true);
        globalRightTime = rightTime;
        HBox timesRow = controlsUtil.createTimesRow(leftTime, rightTime);
        HBox progressRow = controlsUtil.createProgressRow(progressSlider);
        // Original line — touch mat karo
        // LedVuMeter initialize karo PEHLE sliderContainer ke
        ledVuMeter = new LedVuMeter();
        if (audioCallbackHandler != null) {
            ledVuMeter.setAudioCallbackHandler(audioCallbackHandler);
        }

        // Original line — touch mat karo
        VBox sliderContainer = controlsUtil.createSliderContainer(titleCentered, timesRow, progressRow);
        // Ab sliderContainer ka pehla child (title row) StackPane mein wrap karo
        try {
            // sliderContainer ka index 0 = title label node
            Node titleNode = sliderContainer.getChildren().get(0);
            sliderContainer.getChildren().remove(0);

            StackPane titleWithVu = new StackPane();
            titleWithVu.getChildren().addAll(titleNode, ledVuMeter);
            StackPane.setAlignment(titleNode, Pos.CENTER);
            StackPane.setAlignment(ledVuMeter, Pos.CENTER_RIGHT);
            ledVuMeter.setTranslateY(2);
            ledVuMeter.setTranslateX(-86); // right side se thoda andar

            sliderContainer.getChildren().add(0, titleWithVu);
        } catch (Exception e) {
            e.printStackTrace();
        }
        HBox controlsWrapper = controlsUtil.createControls(progressSlider, playlistPill);
        globalControlsWrapper = controlsWrapper;

        HBox bottomBar = controlsUtil.createBottomBar();
        globalBottomBar = bottomBar;

        Label downloadLabel = controlsUtil.getDownloadLabel(bottomBar);
        globalDownloadLabel = downloadLabel;

        if (downloadLabel != null) {
            bottomBar.getChildren().remove(downloadLabel);
            downloadLabel.setPadding(new javafx.geometry.Insets(6, 0, 0, 6));
            downloadLabel.getStyleClass().remove("download-label");
            downloadLabel.getStyleClass().add("download-label-left");
            leftAlbumVBox.getChildren().add(downloadLabel);
        }

        StackPane combinedBottom = new StackPane();
        bottomBar.setPickOnBounds(false);
        controlsWrapper.setPickOnBounds(false);
        combinedBottom.getChildren().addAll(bottomBar, controlsWrapper);
        StackPane.setAlignment(bottomBar, Pos.CENTER);

        VBox contentVBox = new VBox();
        contentVBox.setSpacing(0);
        contentVBox.getChildren().addAll(header, topRow, sliderContainer, combinedBottom);
        VBox.setVgrow(topRow, Priority.ALWAYS);

        BorderPane mainPane = new BorderPane();
        mainPane.getStyleClass().add("root");
        mainPane.setLeft(sidebar);
        mainPane.setCenter(contentVBox);

        Pane rootOverlay = new Pane();
        mainPane.setPrefSize(1200, 720);
        mainPane.prefWidthProperty().bind(rootOverlay.widthProperty());
        mainPane.prefHeightProperty().bind(rootOverlay.heightProperty());

        rootOverlay.getChildren().addAll(mainPane, playlistDropdownCard);

        Scene scene = new Scene(rootOverlay, 1200, 720);
        scene.getStylesheets().add(getClass().getResource("/styles/style.css").toExternalForm());
        playlistDropdownCard.getStylesheets().add(scene.getStylesheets().get(0));

        headerUtil.loadFonts(getClass());
        scene.getRoot().setStyle("-fx-font-family: 'Poppins', 'Noto Sans', 'Noto Sans JP', 'Noto Sans SC', 'Noto Sans" +
                " Arabic', 'Noto Sans Devanagari';");
        albumUtil.bindImageSize(img, scene, progressRow, titleCentered);

        dropdownUtil.setupDropdownHandlersWithValidation(
                playlistPill,
                playlistDropdownCard,
                playlistMaster,
                playlistViewItems,
                playlistCurrent,
                scene,
                rootOverlay,
                img,
                this::hideDropdown,
                selectedPlaylistName -> {
                    PlaylistSequence selectedSeq = findSequenceByTitle(selectedPlaylistName);
                    if (selectedSeq != null && (selectedSeq.isNormal() || selectedSeq.isDefault())) {
                        PlaylistSequence activeScheduled = getActiveScheduledSequence();
                        if (activeScheduled != null) {
                            Platform.runLater(() -> {
                                String lang = LanguageManager.getLangCode();
                                String alertTitle = "es".equals(lang) ? "Secuencia Programada Activa" : "Scheduled Sequence Active";
                                String alertHeader = "es".equals(lang) ? "No se puede activar la secuencia normal" : "Cannot activate normal sequence";
                                String alertMessage = "es".equals(lang)
                                        ? "La secuencia programada \"" + activeScheduled.getTitle() + "\" está activa actualmente.\nPara activar una secuencia normal, primero debe quitar la programación de la secuencia activa."
                                        : "The scheduled sequence \"" + activeScheduled.getTitle() + "\" is currently active.\nTo activate a normal sequence, you must first remove the schedule from the active sequence.";

                                Alert alert = new Alert(Alert.AlertType.WARNING);
                                alert.setTitle(alertTitle);
                                alert.setHeaderText(alertHeader);
                                alert.setContentText(alertMessage);
                                alert.showAndWait();
                            });
                            return false;
                        }

                        if (selectedSeq.isDefault()) {
                            asyncExecutor.submit(() -> apiService.deactivateNormalSequence());
                            for (PlaylistSequence s : currentSequences) {
                                s.setActiveNormal(false);
                            }
                        } else {
                            if (selectedSeq.getId() != null) {
                                final int sId = selectedSeq.getId();
                                asyncExecutor.submit(() -> apiService.activateNormalSequence(sId));
                            }
                            for (PlaylistSequence s : currentSequences) {
                                s.setActiveNormal(s == selectedSeq);
                            }
                        }
                    }

                    prefs.remove(PREF_RESUME_PLAYLIST);
                    prefs.remove(PREF_RESUME_TRACK_ID);
                    prefs.remove(PREF_RESUME_TIME);
                    switchToSequenceWithFade(selectedPlaylistName);
                    return true;
                });

        primaryStage.titleProperty().bind(
                LanguageManager.createStringBinding("app.title"));
        primaryStage.setScene(scene);
        primaryStage.setMinWidth(1150);
        primaryStage.setMinHeight(650);

        primaryStage.setOnCloseRequest(event -> {
            event.consume();
            String lang = com.musicplayer.scamusica.manager.LanguageManager.getLangCode();
            String title = "es".equals(lang) ? "¿Está seguro de cerrar la App?" : "Are you sure you want to close the App?";
            String subtitle = "es".equals(lang) ? "Se detendrá la reproducción de música" : "Music playback will stop";

            new LeavingPopup().show(primaryStage, title, subtitle, new LeavingPopup.Callback() {
                @Override
                public void onYes() {
                    shutdownApp();
                    javafx.application.Platform.exit();
                    System.exit(0);
                }

                @Override
                public void onNo() {
                }
            });
        });

        primaryStage.show();

        Platform.runLater(() -> {
            controlsUtil.setupSliderFill(progressSlider);

            Slider volumeSlider = controlsUtil.getVolumeSlider(bottomBar);
            controlsUtil.setupVolumeSliderFill(controlsUtil.getVolumeSlider(bottomBar));

            double savedVolume = Math.max(0.0, Math.min(100.0, prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME)));
            volumeSlider.setValue(savedVolume);
            vlcPlayer.audio().setVolume(toSafeVlcVolume((int) savedVolume));
            if (crossfadeEngine != null) {
                crossfadeEngine.setTargetVolume((int) savedVolume);
            }

            volumeSlider.valueProperty().addListener((obs, oldVal, newVal) -> {
                int vol = Math.max(0, Math.min(100, newVal.intValue()));
                if (adPlayer != null && adPlayer.isPlayingAd()) {
                    vlcPlayer.audio().setVolume(toSafeVlcVolume(vol));
                    return;
                }
                prefs.putDouble(PREF_VOLUME, (double) vol);
                if (crossfadeEngine != null) {
                    crossfadeEngine.setTargetVolume(vol);
                } else {
                    vlcPlayer.audio().setVolume(toSafeVlcVolume(vol));
                }
            });

            progressSlider.setOnMouseReleased(e -> {
                float pos = (float) (progressSlider.getValue() / 100.0);
                vlcPlayer.controls().setPosition(pos);
            });

            currentPlaylistName = playlistCurrent[0];
            try {
                loadPlaylistAndStart(
                        playlistCurrent[0],
                        albumHeading,
                        titleCentered,
                        progressSlider,
                        leftTime,
                        rightTime,
                        controlsWrapper,
                        bottomBar,
                        downloadLabel,
                        true);

                setupBigPlayBehaviour(
                        albumHeading,
                        titleCentered,
                        controlsWrapper,
                        progressSlider,
                        leftTime,
                        rightTime,
                        bottomBar,
                        downloadLabel);

            } catch (URISyntaxException e) {
                throw new RuntimeException(e);
            }

            Button forwardBtn = null;
            HBox forwardBox = null;
            try {
                forwardBox = (HBox) controlsWrapper.getChildren().get(2);
                forwardBtn = (Button) forwardBox.getChildren().get(0);
            } catch (Exception ex) {
                forwardBtn = (Button) controlsWrapper.lookup("#forwardButton");
            }

            if (forwardBtn != null) {
                final Button finalForwardBtn = forwardBtn;
                javafx.event.EventHandler<javafx.scene.input.MouseEvent> fwdHandler = e -> {
                    e.consume();
                    if (crossfadeEngine != null) {
                        crossfadeEngine.cancelCrossfade();
                    }
                    finalForwardBtn.getStyleClass().add("control-active");
                    Platform.runLater(() -> finalForwardBtn.getStyleClass().remove("control-active"));

                    try {
                        playNextTrack(
                                albumHeading,
                                titleCentered,
                                progressSlider,
                                leftTime,
                                rightTime,
                                controlsWrapper,
                                bottomBar,
                                downloadLabel);
                    } catch (Exception ex) {
                        ex.printStackTrace();
                    }
                };

                finalForwardBtn.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, fwdHandler);
                if (forwardBox != null) {
                    forwardBox.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, fwdHandler);
                }
            }
        });

        // 🔥 START QUEUE WORKER
        queueWorkerThread = new Thread(() -> {
            while (running) {
                try {
                    Runnable task = operationQueue.take();
                    task.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        });

        queueWorkerThread.setDaemon(true);
        queueWorkerThread.start();

        // 🔥 START SCHEDULER
        schedular = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "SyncScheduler");
            t.setDaemon(true);
            return t;
        });

        schedular.scheduleAtFixedRate(() -> {
            operationQueue.add(() -> {
                if (!NetworkMonitor.getInstance().isOnline()) {
                    AppLogger.log("[SYNC] Offline — skipping server sync");
                    return;
                }
                try {
                    syncWithServer();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
        }, 30, 300, java.util.concurrent.TimeUnit.SECONDS);
        schedular.scheduleAtFixedRate(() -> {
            try {
                checkAndApplyVolumeSchedule();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, 0, 30, java.util.concurrent.TimeUnit.SECONDS);
        
        schedular.scheduleAtFixedRate(() -> {
            try {
                checkAndApplySequenceSchedule();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, 15, 30, java.util.concurrent.TimeUnit.SECONDS);

        schedular.scheduleAtFixedRate(() -> {
            try {
                File tempDir = new File(System.getProperty("user.home")
                        + File.separator + ".scamusica"
                        + File.separator + "temp");
                if (tempDir.exists() && tempDir.isDirectory()) {
                    File[] files = tempDir.listFiles((dir, name) -> name.startsWith("play_") && name.endsWith(".mp3"));
                    if (files != null) {
                        long now = System.currentTimeMillis();
                        for (File f : files) {
                            // Keep files for 2 hours to avoid deleting currently playing long mixes
                            if (now - f.lastModified() > 2 * 60 * 60 * 1000L) {
                                f.delete();
                            }
                        }
                    }
                }
            } catch (Exception e) {
                AppLogger.log("[TEMP] Sweep error: " + e.getMessage());
            }
        }, 30, 30, java.util.concurrent.TimeUnit.MINUTES);

        // Start WebSocket listener for real-time remote commands
        try {
            WebSocketListener.getInstance().setMessageHandler(msg -> {
                try {
                    if (!msg.has("type")) return;
                    String type = msg.get("type").getAsString();
                    if ("ACTIVATE_NORMAL_SEQUENCE".equals(type) || "DEACTIVATE_NORMAL_SEQUENCE".equals(type)) {
                        Integer targetPlayerId = msg.has("playerId") && !msg.get("playerId").isJsonNull()
                                ? msg.get("playerId").getAsInt() : null;
                        Integer selfPlayerId = com.musicplayer.scamusica.manager.SessionManager.getUserId();
                        if (targetPlayerId != null && selfPlayerId != null && !targetPlayerId.equals(selfPlayerId)) {
                            return; // Event intended for a different player
                        }
                    }
                    if ("ACTIVATE_NORMAL_SEQUENCE".equals(type)) {
                        String targetTitle = msg.has("sequenceTitle") && !msg.get("sequenceTitle").isJsonNull()
                                ? msg.get("sequenceTitle").getAsString() : null;
                        if (targetTitle != null && !targetTitle.equals(currentPlaylistName)) {
                            PlaylistSequence activeScheduled = getActiveScheduledSequence();
                            if (activeScheduled == null) {
                                AppLogger.log("[WS] Received ACTIVATE_NORMAL_SEQUENCE: " + targetTitle);
                                apiService.clearCache();
                                if (currentSequences != null) {
                                    for (PlaylistSequence s : currentSequences) {
                                        s.setActiveNormal(targetTitle.equals(s.getTitle()));
                                    }
                                }
                                Platform.runLater(() -> switchToSequenceWithFade(targetTitle));
                            } else {
                                AppLogger.log("[WS] Blocked normal activation because scheduled sequence is active: " + activeScheduled.getTitle());
                            }
                        }
                    } else if ("DEACTIVATE_NORMAL_SEQUENCE".equals(type)) {
                        AppLogger.log("[WS] Received DEACTIVATE_NORMAL_SEQUENCE");
                        apiService.clearCache();
                        if (currentSequences != null) {
                            for (PlaylistSequence s : currentSequences) {
                                s.setActiveNormal(false);
                            }
                        }
                        String fallbackTitle = resolveTargetSequenceTitle();
                        if (fallbackTitle != null && !fallbackTitle.equals(currentPlaylistName)) {
                            Platform.runLater(() -> switchToSequenceWithFade(fallbackTitle));
                        }
                    }
                } catch (Exception e) {
                    AppLogger.log("[WS] Error handling message: " + e.getMessage());
                }
            });
            startupDelayer.schedule(() -> WebSocketListener.getInstance().start(), 5, TimeUnit.SECONDS);
        } catch (Exception wsEx) {
            AppLogger.log("[PlayerController] Failed to initialize WebSocketListener: " + wsEx.getMessage());
        }
    }

    private void syncWithServer() {
        AppLogger.log("[SYNC] Checking server updates for playlist: " + currentPlaylistName);
        apiService.clearCache();

        if (!NetworkMonitor.getInstance().isOnline()) {
            AppLogger.log("[SYNC] Offline — aborting sync");
            return;
        }

        try {
            VolumeSettings newSettings = apiService.fetchVolumeSettings();
            if (newSettings != null) {
                currentVolumeSettings = newSettings;
                checkAndApplyVolumeSchedule();
            }
        } catch (Exception e) {
            AppLogger.log("[SYNC] Failed to sync volume settings: " + e.getMessage());
        }

        try {
            CrossfadeSettings newCrossfadeSettings = apiService.fetchCrossfadeSettings();
            if (newCrossfadeSettings != null) {
                currentCrossfadeSettings = newCrossfadeSettings;
                if (crossfadeEngine != null) {
                    crossfadeEngine.setCrossfadeEnabled(newCrossfadeSettings.isCrossfadeEnabled());
                    crossfadeEngine.setCrossfadeDuration(newCrossfadeSettings.getCrossfadeDuration());
                }
                AppLogger.log("[SYNC] Crossfade settings updated: enabled="
                        + newCrossfadeSettings.isCrossfadeEnabled()
                        + ", duration=" + newCrossfadeSettings.getCrossfadeDuration() + "s");
            }
        } catch (Exception e) {
            AppLogger.log("[SYNC] Failed to sync crossfade settings: " + e.getMessage());
        }

        try {
            syncAdsFromServer();
        } catch (Exception e) {
            AppLogger.log("[SYNC] Ad sync failed: " + e.getMessage());
        }

        // ✅ Playlist titles sync with Auto-Switch
        try {
            List<PlaylistSequence> fetchedSequences = apiService.fetchPlaylistSequences();
            List<PlaylistSequence> serverSequences;

            if (fetchedSequences == null) {
                serverSequences = new ArrayList<>();
                serverSequences.add(new PlaylistSequence("Default", null, null));
                AppLogger.log("[SYNC] API returned null sequences, falling back to Default sequence.");
            } else if (fetchedSequences.isEmpty()) {
                AppLogger.log("[SYNC] API returned empty sequences (No sequence assigned).");
                serverSequences = new ArrayList<>();
            } else {
                serverSequences = fetchedSequences;
            }

            // Update current sequences list
            this.currentSequences = new ArrayList<>(serverSequences);
            List<String> serverTitles = serverSequences.stream().map(PlaylistSequence::getTitle).collect(Collectors.toList());

            if (serverTitles.isEmpty()) {
                AppLogger.log("[SYNC] No sequence assigned. Clearing player and downloads.");
                
                final List<String> emptyList = new ArrayList<>();
                asyncExecutor.submit(() -> {
                    try {
                        cleanupOrphanedSequences(emptyList);
                    } catch (Exception e) {
                        AppLogger.log("[SYNC] Orphaned sequence cleanup failed: " + e.getMessage());
                    }
                });

                Platform.runLater(() -> {
                    try {
                        if (downloadManager != null) {
                            downloadManager.stop();
                            downloadManager = null;
                        }
                        if (vlcPlayer != null) {
                            vlcPlayer.controls().stop();
                        }
                        
                        playQueue.clear();
                        currentDownloadSequence.clear();
                        idToStyleMap.clear();
                        playlistMaster.clear();
                        playlistCurrent[0] = null;
                        currentPlaylistName = null;
                        
                        if (playlistPill != null) {
                            Label textLabel = (Label) playlistPill.getChildren().get(0);
                            textLabel.setText("No Sequence");
                        }
                        
                        globalTitleLabel.textProperty().unbind();
                        globalTitleLabel.setText("No Songs");
                        globalAlbumHeading.textProperty().unbind();
                        globalAlbumHeading.setText("No Sequence Assigned");
                        if (albumImageView != null) {
                            albumImageView.setImage(defaultAlbumImage);
                        }
                        
                        albumUtil.setSongCount(0);
                        totalDownloadedCounter.set(0);
                        currentGenreDownloadedCount.set(0);
                        currentGenreTotalFiles = 0;
                        if (globalDownloadLabel != null) {
                            updateGenreDownloadLabel(globalDownloadLabel);
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
                
                return; // Stop further sync
            }

            List<String> selectableTitles = getSelectableDropdownTitles();
            String targetSequenceTitle = resolveTargetSequenceTitle();

            boolean sequenceSwitched = false;
            String nextSequence = null;

            if (currentPlaylistName == null || !serverTitles.contains(currentPlaylistName)) {
                if (targetSequenceTitle != null) {
                    nextSequence = targetSequenceTitle;
                    AppLogger.log("[SYNC] Current sequence missing/null. Switching to target: " + nextSequence);
                    sequenceSwitched = true;
                }
            } else if (targetSequenceTitle != null && !targetSequenceTitle.equals(currentPlaylistName)) {
                nextSequence = targetSequenceTitle;
                AppLogger.log("[SYNC] Active sequence state changed on server. Switching to: " + nextSequence);
                sequenceSwitched = true;
            }

            if (!selectableTitles.equals(playlistMaster)) {
                final List<String> updatedMaster = new ArrayList<>(selectableTitles);
                Platform.runLater(() -> {
                    playlistMaster.clear();
                    playlistMaster.addAll(updatedMaster);
                    playlistViewItems.setAll(
                            playlistMaster.stream()
                                    .filter(s -> !s.equals(playlistCurrent[0]))
                                    .collect(Collectors.toList()));
                });
                AppLogger.log("[SYNC] Selectable dropdown titles updated: " + selectableTitles.size());
            }

            // ✅ Cleanup orphaned sequence folders (runs on background thread)
            final List<String> titlesForCleanup = new ArrayList<>(serverTitles);
            asyncExecutor.submit(() -> {
                try {
                    // Pre-cache tracks, download sequences, and queue song files for all assigned/upcoming sequences
                    for (String seqTitle : titlesForCleanup) {
                        if (seqTitle == null || seqTitle.equals(currentPlaylistName)) continue;
                        try {
                            List<PlaylistTrack> preTracks = apiService.fetchTracksForGenre(seqTitle);
                            apiService.fetchDownloadSequenceForGenre(seqTitle);
                            if (downloadManager != null && preTracks != null) {
                                for (PlaylistTrack pt : preTracks) {
                                    if (pt == null || pt.getId() == null) continue;
                                    File songFile = new File(SONGS_DIR, "song-" + pt.getId() + ".dat");
                                    if (!songFile.exists() || songFile.length() <= 10_000) {
                                        if (pt.getUrl() != null) {
                                            downloadManager.registerFallbackUrl(pt.getId(), pt.getUrl());
                                        }
                                        downloadManager.queueDownload(pt.getId());
                                    }
                                }
                            }
                        } catch (Exception preEx) {
                            AppLogger.log("[SYNC] Pre-cache failed for '" + seqTitle + "': " + preEx.getMessage());
                        }
                    }
                    cleanupOrphanedSequences(titlesForCleanup);
                } catch (Exception e) {
                    AppLogger.log("[SYNC] Orphaned sequence cleanup failed: " + e.getMessage());
                }
            });

            if (sequenceSwitched && nextSequence != null) {
                switchToSequenceWithFade(nextSequence);
                return; // Sequence switched, skip track sync for old sequence
            }
            
            Platform.runLater(() -> {
                try {
                    if (playlistPill != null && playlistCurrent[0] != null) {
                        dropdownUtil.updatePillVisual(playlistPill, playlistCurrent[0]);
                    }
                    playlistViewItems.setAll(
                            playlistMaster.stream()
                                    .filter(s -> !s.equals(playlistCurrent[0]))
                                    .collect(Collectors.toList()));
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });

        } catch (Exception e) {
            AppLogger.log("[SYNC] Playlist title sync failed: " + e.getMessage());
        }

        // ============================================
        // TRACK SYNC FOR CURRENT SEQUENCE
        // ============================================
        try {
            String currentPlaylist = currentPlaylistName;
            if (currentPlaylist == null)
                return;

            List<PlaylistTrack> serverTracks = apiService.fetchTracksForGenre(currentPlaylist);
            AppLogger.log("[SYNC] Server tracks count: " + (serverTracks != null ? serverTracks.size() : 0));

            if (serverTracks == null)
                return;

            List<Integer> serverDownloadSeq = apiService.fetchDownloadSequenceForGenre(currentPlaylist);
            if (serverDownloadSeq != null) {
                currentDownloadSequence = new ArrayList<>(serverDownloadSeq);
            }
            
            idToStyleMap.clear();
            for (PlaylistTrack t : serverTracks) {
                idToStyleMap.put(t.getId(), t.getFolderTitle());
            }

            // Removed legacy downloads references

            List<Integer> serverIds = serverTracks.stream()
                    .map(PlaylistTrack::getId)
                    .collect(Collectors.toList());

            String serverSig = apiService.fetchSequenceSignature(currentPlaylist);
            List<Integer> sortedUniqueServerIds = serverIds.stream()
                    .distinct()
                    .sorted()
                    .collect(Collectors.toList());

            if (serverSig != null) {
                if (serverSig.equals(lastSequenceSignature)) {
                    AppLogger.log("[SYNC] No changes detected");
                    return; // no change
                }
                lastSequenceSignature = serverSig;
                lastServerIds = sortedUniqueServerIds;
            } else {
                if (sortedUniqueServerIds.equals(lastServerIds)) {
                    AppLogger.log("[SYNC] No changes detected");
                    return; // no change
                }
                lastServerIds = sortedUniqueServerIds;
            }

            List<Integer> localIds;
            synchronized (playQueue) {
                localIds = playQueue.stream()
                        .map(PlaylistTrack::getId)
                        .collect(Collectors.toList());
            }

            java.util.Set<Integer> toAdd = new java.util.HashSet<>(serverIds);
            toAdd.removeAll(localIds);

            java.util.Set<Integer> toDelete = new java.util.HashSet<>(localIds);
            toDelete.removeAll(serverIds);

            AppLogger.log("[SYNC] To Add: " + toAdd);
            AppLogger.log("[SYNC] To Delete: " + toDelete);

            // 🔥 FIX: If downloadManager is null (was never created because 0 songs at startup)
            // and new songs are now available, trigger a full playlist reload which will
            // create the DownloadManager, queue downloads, and start playback automatically.
            if (downloadManager == null && !toAdd.isEmpty()) {
                AppLogger.log("[SYNC] DownloadManager is null but " + toAdd.size()
                        + " new tracks detected. Triggering full playlist reload for: " + currentPlaylistName);

                final String reloadPlaylistName = currentPlaylistName;
                Platform.runLater(() -> {
                    try {
                        loadPlaylistAndStart(
                                reloadPlaylistName,
                                globalAlbumHeading,
                                globalTitleLabel,
                                globalProgressSlider,
                                globalLeftTime,
                                globalRightTime,
                                globalControlsWrapper,
                                globalBottomBar,
                                globalDownloadLabel,
                                true
                        );

                        // Update dropdown items in case playlist list changed
                        playlistViewItems.setAll(
                                playlistMaster.stream()
                                        .filter(s -> !s.equals(playlistCurrent[0]))
                                        .collect(Collectors.toList()));

                    } catch (Exception e) {
                        e.printStackTrace();
                        AppLogger.log("[SYNC] Full reload after null downloadManager failed: " + e.getMessage());
                    }
                });
                return; // Skip the rest of sync — loadPlaylistAndStart handles everything
            }

            // ✅ ADD - Queue downloads for new unique files
            for (PlaylistTrack t : serverTracks) {
                if (toAdd.contains(t.getId())) {
                    if (downloadManager != null) {
                        if (t != null && t.getId() != null && t.getUrl() != null) {
                            downloadManager.registerFallbackUrl(t.getId(), t.getUrl());
                        }
                        downloadManager.queueDownload(t.getId());
                    }
                }
            }

            // Remember the currently playing track before we rebuild
            PlaylistTrack playingTrack = null;
            synchronized (playQueue) {
                if (currentTrackIndex >= 0 && currentTrackIndex < playQueue.size()) {
                    playingTrack = playQueue.get(currentTrackIndex);
                }

                // ✅ UPDATE UI COUNTERS USING ALREADY-FETCHED DOWNLOAD SEQUENCE
                if (currentDownloadSequence != null && !currentDownloadSequence.isEmpty()) {
                    final int total = new java.util.HashSet<>(currentDownloadSequence).size();
                    Platform.runLater(() -> {
                        currentGenreTotalFiles = total;
                        if (globalDownloadLabel != null) {
                            updateGenreDownloadLabel(globalDownloadLabel);
                        }
                    });
                }

                // ✅ REBUILD play queue to perfectly match the new sequence
                playQueue.clear();
                playQueue.addAll(serverTracks);
                reorderTracksBySequence(playQueue, currentDownloadSequence);

                if (playingTrack != null) {
                    int newIndex = -1;
                    for (int i = 0; i < playQueue.size(); i++) {
                        if (Objects.equals(playQueue.get(i).getId(), playingTrack.getId())) {
                            newIndex = i;
                            break;
                        }
                    }
                    if (newIndex != -1) {
                        currentTrackIndex = newIndex;
                    } else {
                        // Current track was removed, will be handled by DELETE block
                        // Default to -1 so that playNextTrack will start at index 0
                        currentTrackIndex = -1;
                    }
                }
                AppLogger.log("[SYNC] Rebuilt play queue to match updated sequence. New size: " + playQueue.size());
            }

            // ✅ DELETE
            if (!toDelete.isEmpty() && downloadManager != null) {
                downloadManager.removeFromQueue(toDelete);
            }
            for (Integer id : toDelete) {

                deleteSongFile(id);

                if (playingTrack != null && Objects.equals(playingTrack.getId(), id)) {
                    Platform.runLater(() -> {
                        try {
                            playNextTrack(null, null, null, null, null, null, null, null);
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    });
                }
            }

            // Update Total files count for UI
            try {
                if (currentDownloadSequence != null && !currentDownloadSequence.isEmpty()) {
                    currentGenreTotalFiles = new java.util.HashSet<>(currentDownloadSequence).size();
                } else {
                    currentGenreTotalFiles = serverTracks.size();
                }
                
                Set<Integer> validIds = new HashSet<>();
                if (currentDownloadSequence != null && !currentDownloadSequence.isEmpty()) {
                    validIds.addAll(currentDownloadSequence);
                } else if (serverTracks != null) {
                    for (PlaylistTrack t : serverTracks) {
                        validIds.add(t.getId());
                    }
                }
                int existingInGenre = countExistingSongFiles(validIds);
                currentGenreDownloadedCount.set(existingInGenre);

                recomputeGlobalCountAndUpdateUI(false);

                if (globalDownloadLabel != null) {
                    Platform.runLater(() -> {
                        updateGenreDownloadLabel(globalDownloadLabel);
                    });
                }
            } catch (Exception e) {
                AppLogger.log("[SYNC] Failed to update download sequence count: " + e.getMessage());
            }

        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private PlaylistSequence findSequenceByTitle(String title) {
        if (title == null || currentSequences == null) return null;
        for (PlaylistSequence seq : currentSequences) {
            if (title.equals(seq.getTitle())) {
                return seq;
            }
        }
        return null;
    }

    private PlaylistSequence getActiveScheduledSequence() {
        if (currentSequences == null || currentSequences.isEmpty()) return null;
        java.time.ZoneId utc = java.time.ZoneId.of("UTC");
        java.time.LocalDate today = java.time.LocalDate.now(utc);
        java.time.LocalTime now = java.time.LocalTime.now(utc);
        for (PlaylistSequence seq : currentSequences) {
            if (seq.isScheduled() && seq.getStartTime() != null && seq.getEndTime() != null) {
                try {
                    if (seq.getStartDate() != null && !seq.getStartDate().trim().isEmpty()) {
                        java.time.LocalDate sd = java.time.LocalDate.parse(seq.getStartDate().trim().substring(0, 10));
                        if (today.isBefore(sd)) continue;
                    }
                    if (seq.getEndDate() != null && !seq.getEndDate().trim().isEmpty()) {
                        java.time.LocalDate ed = java.time.LocalDate.parse(seq.getEndDate().trim().substring(0, 10));
                        if (today.isAfter(ed)) continue;
                    }
                    java.time.LocalTime start = java.time.LocalTime.parse(seq.getStartTime());
                    java.time.LocalTime end = java.time.LocalTime.parse(seq.getEndTime());
                    boolean isActive;
                    if (start.isBefore(end)) {
                        isActive = !now.isBefore(start) && now.isBefore(end);
                    } else {
                        // Crosses midnight
                        isActive = !now.isBefore(start) || now.isBefore(end);
                    }
                    if (isActive) {
                        return seq;
                    }
                } catch (Exception ex) {
                    AppLogger.log("[PlayerController] Failed to parse schedule time: " + ex.getMessage());
                }
            }
        }
        return null;
    }

    private PlaylistSequence getActiveNormalSequence() {
        if (currentSequences == null || currentSequences.isEmpty()) return null;
        for (PlaylistSequence seq : currentSequences) {
            if (seq.isNormal() && seq.isActiveNormal()) {
                return seq;
            }
        }
        return null;
    }

    private List<String> getSelectableDropdownTitles() {
        List<String> titles = new ArrayList<>();
        if (currentSequences == null || currentSequences.isEmpty()) return titles;

        PlaylistSequence activeScheduled = getActiveScheduledSequence();
        String activeScheduledTitle = (activeScheduled != null) ? activeScheduled.getTitle() : null;

        for (PlaylistSequence seq : currentSequences) {
            if (seq.getTitle() == null || seq.getTitle().trim().isEmpty()) continue;
            if (seq.isNormal()) {
                if (!titles.contains(seq.getTitle())) {
                    titles.add(seq.getTitle());
                }
            } else if (seq.isDefault() && activeScheduled == null) {
                if (!titles.contains(seq.getTitle())) {
                    titles.add(seq.getTitle());
                }
            } else if (seq.isScheduled() && activeScheduledTitle != null && activeScheduledTitle.equals(seq.getTitle())) {
                if (!titles.contains(seq.getTitle())) {
                    titles.add(seq.getTitle());
                }
            }
        }
        return titles;
    }

    private String resolveTargetSequenceTitle() {
        if (currentSequences == null || currentSequences.isEmpty()) return null;

        // 1. Active scheduled sequence takes highest priority
        PlaylistSequence activeScheduled = getActiveScheduledSequence();
        if (activeScheduled != null && activeScheduled.getTitle() != null) {
            return activeScheduled.getTitle();
        }

        // 2. Explicitly activated normal sequence
        PlaylistSequence activeNormal = getActiveNormalSequence();
        if (activeNormal != null && activeNormal.getTitle() != null) {
            return activeNormal.getTitle();
        }

        // 3. Default sequence fallback when nothing is scheduled or activated
        for (PlaylistSequence seq : currentSequences) {
            if (seq.isDefault() && seq.getTitle() != null) {
                return seq.getTitle();
            }
        }

        // 4. First available non-scheduled sequence, or first sequence
        for (PlaylistSequence seq : currentSequences) {
            if (!seq.isScheduled() && seq.getTitle() != null) {
                return seq.getTitle();
            }
        }
        return currentSequences.get(0).getTitle();
    }

    private void checkAndApplySequenceSchedule() {
        if (currentSequences == null || currentSequences.isEmpty()) return;

        PlaylistSequence activeScheduled = getActiveScheduledSequence();

        if (activeScheduled != null && activeScheduled.getTitle() != null) {
            if (!activeScheduled.getTitle().equals(currentPlaylistName)) {
                AppLogger.log("[SequenceScheduler] Scheduled time reached! Switching to sequence: " + activeScheduled.getTitle());
                switchToSequenceWithFade(activeScheduled.getTitle());
            }
        } else {
            // No scheduled sequence active right now.
            // If current playlist was a scheduled sequence that has ended,
            // fall back to active normal sequence or Default sequence
            PlaylistSequence currentSeq = findSequenceByTitle(currentPlaylistName);
            if (currentSeq != null && currentSeq.isScheduled()) {
                String fallback = resolveTargetSequenceTitle();
                if (fallback != null && !fallback.equals(currentPlaylistName)) {
                    AppLogger.log("[SequenceScheduler] Scheduled sequence ended. Switching to: " + fallback);
                    switchToSequenceWithFade(fallback);
                }
            }
        }
    }

    private boolean isAdPlayingOrResuming() {
        return isResumingSongFromAd || (adPlayer != null && (adPlayer.isPlayingAd() || adPlayer.isSongPausedForAds()));
    }

    private void switchToSequenceWithFade(String nextSequence) {
        if (nextSequence == null || nextSequence.equals(currentPlaylistName) || isSequenceSwitching) return;
        if (isAdPlayingOrResuming()) {
            pendingSequenceAfterAd = nextSequence;
            AppLogger.log("[SequenceSwitch] Ad is currently playing — deferring sequence switch until ad finishes: " + nextSequence);
            return;
        }
        isSequenceSwitching = true;

        uk.co.caprica.vlcj.player.base.MediaPlayer activeMp =
                (crossfadeEngine != null && crossfadeEngine.getActivePlayer() != null)
                        ? crossfadeEngine.getActivePlayer()
                        : vlcPlayer;

        boolean isPlaying = false;
        try {
            isPlaying = activeMp != null && activeMp.status().isPlaying();
        } catch (Exception ignored) {}

        final boolean wasPlaying = isPlaying;

        Thread fadeThread = new Thread(() -> {
            try {
                // Pre-fetch tracks & download sequence while current song keeps playing
                List<PlaylistTrack> fetchedTracks = null;
                List<Integer> downloadSeq = null;
                String seqSig = null;
                try {
                    fetchedTracks = apiService.fetchTracksForGenre(nextSequence);
                    downloadSeq = apiService.fetchDownloadSequenceForGenre(nextSequence);
                    seqSig = apiService.fetchSequenceSignature(nextSequence);
                } catch (Exception ignored) {}
                final String finalSeqSig = seqSig;

                if (!wasPlaying || crossfadeEngine == null || fetchedTracks == null || fetchedTracks.isEmpty()) {
                    Platform.runLater(() -> {
                        try {
                            switchToSequence(nextSequence);
                        } finally {
                            isSequenceSwitching = false;
                        }
                    });
                    return;
                }

                if (downloadSeq == null) {
                    downloadSeq = new ArrayList<>();
                }

                final List<PlaylistTrack> reorderedTracks = new ArrayList<>(fetchedTracks);
                reorderTracksBySequence(reorderedTracks, downloadSeq);
                final PlaylistTrack firstTrack = reorderedTracks.get(0);
                final List<Integer> finalDownloadSeq = downloadSeq;

                // Prepare incoming media (decrypt from disk if available, else stream URL)
                String mediaPath = null;
                File tempFile = null;
                try {
                    File encryptedFile = new File(SONGS_DIR, "song-" + firstTrack.getId() + ".dat");
                    if (encryptedFile.exists() && encryptedFile.length() > 10_000) {
                        tempFile = decryptToTemp(encryptedFile);
                        mediaPath = tempFile.getAbsolutePath();
                    } else if (NetworkMonitor.getInstance().isOnline() && firstTrack.getUrl() != null) {
                        String safeUrl = encodeMediaUrl(firstTrack.getUrl());
                        if (!safeUrl.contains(".mp3")) {
                            safeUrl += "?ext=.mp3";
                        }
                        mediaPath = safeUrl;
                    }
                } catch (Exception ex) {
                    AppLogger.log("[SequenceCrossfade] Failed to prepare first track: " + ex.getMessage());
                }

                if (mediaPath == null) {
                    Platform.runLater(() -> {
                        try {
                            switchToSequence(nextSequence);
                        } finally {
                            isSequenceSwitching = false;
                        }
                    });
                    return;
                }

                final String finalMediaPath = mediaPath;
                final File finalTempFile = tempFile;
                final int targetUiVol = Math.max(0, Math.min(100, (int) prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME)));

                Platform.runLater(() -> {
                    try {
                        AppLogger.log("[SequenceCrossfade] Crossfading smoothly into sequence: " + nextSequence
                                + " (first track: " + firstTrack.getTitle() + ")");

                        crossfadeEngine.cancelCrossfade(true);

                        currentPlaylistName = nextSequence;
                        playlistCurrent[0] = nextSequence;

                        if (playlistPill != null) {
                            Label textLabel = (Label) playlistPill.getChildren().get(0);
                            textLabel.setText(nextSequence);
                            dropdownUtil.updatePillVisual(playlistPill, nextSequence);
                        }

                        List<String> selectable = getSelectableDropdownTitles();
                        if (!selectable.isEmpty()) {
                            playlistMaster.clear();
                            playlistMaster.addAll(selectable);
                        }
                        playlistViewItems.setAll(
                                playlistMaster.stream()
                                        .filter(s -> !s.equals(playlistCurrent[0]))
                                        .collect(Collectors.toList()));

                        if (downloadManager != null) {
                            downloadManager.stop();
                            downloadManager = null;
                        }

                        synchronized (playQueue) {
                            playQueue.clear();
                            playQueue.addAll(reorderedTracks);
                            currentTrackIndex = -1; // onCrossfadeStarted increments to 0
                        }
                        lastServerIds.clear();
                        lastSequenceSignature = finalSeqSig;
                        currentDownloadSequence = new ArrayList<>(finalDownloadSeq);

                        idToStyleMap.clear();
                        for (PlaylistTrack t : reorderedTracks) {
                            idToStyleMap.put(t.getId(), t.getFolderTitle());
                        }
                        recomputeGlobalCountAndUpdateUI(false);

                        Set<Integer> validIds = new HashSet<>(finalDownloadSeq);
                        currentGenreTotalFiles = validIds.size();
                        currentGenreDownloadedCount.set(countExistingSongFiles(validIds));
                        updateGenreDownloadLabel(globalDownloadLabel);

                        if (!finalDownloadSeq.isEmpty()) {
                            downloadManager = new DownloadManager(SONGS_DIR, new DownloadManager.DownloadListener() {
                                @Override public void onDownloadStarted(int songId, File outputFile) {
                                    currentFileProgressFraction = 0.0;
                                    updateGenreDownloadLabel(globalDownloadLabel);
                                }
                                @Override public void onDownloadProgress(int songId, long bytesDownloaded, long contentLength) {
                                    if (contentLength > 0) {
                                        currentFileProgressFraction = Math.min(1.0, (double) bytesDownloaded / contentLength);
                                        updateGenreDownloadLabel(globalDownloadLabel);
                                    }
                                }
                                @Override public void onDownloadCompleted(int songId, File outputFile) {
                                    asyncExecutor.submit(() -> {
                                        recomputeGlobalCountAndUpdateUI(true);
                                        int updatedCount = countExistingSongFiles(new HashSet<>(currentDownloadSequence));
                                        currentGenreDownloadedCount.set(updatedCount);
                                        Platform.runLater(() -> {
                                            currentFileProgressFraction = 0.0;
                                            updateGenreDownloadLabel(globalDownloadLabel);
                                        });
                                    });
                                }
                                @Override public void onDownloadSkipped(int songId, File existingFile) {}
                                @Override public void onDownloadFailed(int songId, Exception ex) {}
                                @Override public void onAllDownloadsFinished() {}
                                @Override public void onCancelled() {}
                            });
                            downloadManager.start();
                            for (PlaylistTrack pt : reorderedTracks) {
                                if (pt != null && pt.getId() != null && pt.getUrl() != null) {
                                    downloadManager.registerFallbackUrl(pt.getId(), pt.getUrl());
                                }
                            }
                            for (Integer id : finalDownloadSeq) {
                                downloadManager.queueDownload(id);
                            }
                        }

                        crossfadeEngine.setTargetVolume(targetUiVol);
                        crossfadeEngine.prepareNextTrack(firstTrack, finalMediaPath, finalTempFile);
                        crossfadeEngine.startCrossfade(2500);
                    } catch (Exception e) {
                        AppLogger.log("[SequenceCrossfade] Crossfade error, falling back: " + e.getMessage());
                        switchToSequence(nextSequence);
                    } finally {
                        isSequenceSwitching = false;
                    }
                });
            } catch (Exception e) {
                isSequenceSwitching = false;
            }
        }, "Sequence-Fade-Thread");
        fadeThread.setDaemon(true);
        fadeThread.start();
    }

    private void switchToSequence(String nextSequence) {
        if (nextSequence == null || nextSequence.equals(currentPlaylistName)) return;
        if (isAdPlayingOrResuming()) {
            pendingSequenceAfterAd = nextSequence;
            AppLogger.log("[SequenceSwitch] Ad is currently playing — deferring sequence switch until ad finishes: " + nextSequence);
            return;
        }

        currentPlaylistName = nextSequence;
        playlistCurrent[0] = nextSequence;
        final String finalNextSeq = nextSequence;

        if (downloadManager != null) {
            downloadManager.stop();
            downloadManager = null;
        }

        Platform.runLater(() -> {
            try {
                if (playlistPill != null) {
                    Label textLabel = (Label) playlistPill.getChildren().get(0);
                    textLabel.setText(finalNextSeq);
                    dropdownUtil.updatePillVisual(playlistPill, finalNextSeq);
                }

                playQueue.clear();

                loadPlaylistAndStart(
                        finalNextSeq,
                        globalAlbumHeading,
                        globalTitleLabel,
                        globalProgressSlider,
                        globalLeftTime,
                        globalRightTime,
                        globalControlsWrapper,
                        globalBottomBar,
                        globalDownloadLabel,
                        true
                );

                List<String> selectable = getSelectableDropdownTitles();
                if (!selectable.isEmpty()) {
                    playlistMaster.clear();
                    playlistMaster.addAll(selectable);
                }
                playlistViewItems.setAll(
                        playlistMaster.stream()
                                .filter(s -> !s.equals(playlistCurrent[0]))
                                .collect(Collectors.toList()));
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
    }

    private void initializeAdSystem() {
        AppLogger.log("[PlayerController] Initializing Ad System");
        apiService.clearCache();

        // 1. Create AdPlayer with listeners
        adPlayer = new AdPlayer(vlcPlayer, new AdPlayer.AdPlaybackListener() {
            @Override
            public void onAdPlaybackStarted(Ad ad, com.musicplayer.scamusica.model.AdAudio adAudio) {

                AppLogger.log("[AdPlayer] Ad started: "
                        + ad.getCampaignName());

                // Log ad play event for server sync
                try {
                    LogSyncService.getInstance()
                            .addAdLog(ad.getId(), ad.getCampaignName(), adAudio != null ? adAudio.getAdTitle() : null, adAudio != null ? adAudio.getAudioFile() : null);
                } catch (Exception syncEx) {
                    AppLogger.log("[AdPlayer] Ad log sync failed: " + syncEx.getMessage());
                }

                Platform.runLater(() -> {
                    try {
                        globalTitleLabel.textProperty().unbind();
                        globalTitleLabel.setText("ADVERTISEMENT");
                        globalAlbumHeading.textProperty().unbind();
                        globalAlbumHeading.setText(ad.getCampaignName());

                        if (globalProgressSlider != null) {
                            globalProgressSlider.setValue(0);
                            globalProgressSlider.setDisable(false);
                            globalProgressSlider.setMouseTransparent(true);
                        }
                        if (globalBottomBar != null && controlsUtil != null) {
                            Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                            if (volumeSlider != null) {
                                volumeSlider.setValue(currentAdVolume);
                            }
                        }
                        if (globalControlsWrapper != null) {
                            globalControlsWrapper.setDisable(true);
                        }

                        setGenreSwitchEnabled(false);

                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void onAdPlaybackFinished(Ad ad) {

                AppLogger.log("[AdPlayer] Ad finished: "
                        + ad.getCampaignName());

                Platform.runLater(() -> {
                    try {
                        synchronized (playQueue) {
                            if (!playQueue.isEmpty() && currentTrackIndex >= 0 && currentTrackIndex < playQueue.size()) {
                                PlaylistTrack track = playQueue.get(currentTrackIndex);
                                if (track != null) {
                                    globalTitleLabel.textProperty().unbind();
                                    globalTitleLabel.setText(track.getTitle());
                                    globalAlbumHeading.textProperty().unbind();
                                    globalAlbumHeading.setText(currentPlaylistName);
                                }
                            }
                        }

                        if (globalProgressSlider != null) {
                            globalProgressSlider.setDisable(false);
                            globalProgressSlider.setMouseTransparent(false);
                        }
                        if (globalControlsWrapper != null) {
                            globalControlsWrapper.setDisable(false);
                        }

                        setGenreSwitchEnabled(true);

                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void onSongPaused(String reason) {
                AppLogger.log("[AdPlayer] Song paused: " + reason);
            }

            @Override
            public void onSongResumed() {
                AppLogger.log("[AdPlayer] Song resuming after ad");
                if (pendingSequenceAfterAd != null) {
                    final String deferredSeq = pendingSequenceAfterAd;
                    pendingSequenceAfterAd = null;
                    isResumingSongFromAd = false;
                    AppLogger.log("[AdPlayer] Executing deferred sequence switch after ad: " + deferredSeq);
                    Platform.runLater(() -> {
                        int originalVol = Math.max(0, Math.min(100, (int) prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME)));
                        if (vlcPlayer != null) {
                            try {
                                vlcPlayer.audio().setVolume(toSafeVlcVolume(originalVol));
                            } catch (Exception ignored) {}
                        }
                        if (crossfadeEngine != null) {
                            crossfadeEngine.setTargetVolume(originalVol);
                        }
                        if (globalBottomBar != null && controlsUtil != null) {
                            Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                            if (volumeSlider != null) {
                                volumeSlider.setValue(originalVol);
                            }
                        }
                        switchToSequence(deferredSeq);
                    });
                    return;
                }
                isResumingSongFromAd = true;

                Platform.runLater(() -> {
                    try {
                        if (!playQueue.isEmpty()) {
                            int resumeIndex = currentTrackIndex;
                            if (resumeIndex < 0 || resumeIndex >= playQueue.size()) {
                                resumeIndex = 0;
                                currentTrackIndex = 0;
                            }
                            PlaylistTrack track = playQueue.get(resumeIndex);

                            File encryptedFile = new File(SONGS_DIR, "song-" + track.getId() + ".dat");

                            if (encryptedFile.exists()) {
                                AppLogger
                                        .log("[AdPlayer] Resuming from local file: " + encryptedFile.getAbsolutePath());
                                asyncExecutor.submit(() -> {
                                    try {
                                        cleanupTempFile();
                                        File tempFile = decryptToTemp(encryptedFile);
                                        synchronized (PlayerController.this) {
                                            currentTempFile = tempFile;
                                        }
                                        Platform.runLater(() -> {
                                            int originalVol = Math.max(0, Math.min(100, (int) prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME)));
                                            long savedTime = adPlayer.getSavedSongTime();
                                            String startTimeOpt = ":start-time=" + (savedTime / 1000.0f);

                                            vlcPlayer.audio().setVolume(0);
                                            vlcPlayer.media().play(tempFile.getAbsolutePath(), startTimeOpt);
                                            vlcPlayer.audio().setVolume(0);

                                            if (globalProgressSlider != null) {
                                                globalProgressSlider.setDisable(false);
                                                globalProgressSlider.setMouseTransparent(false);
                                            }

                                            if (crossfadeEngine != null) {
                                                crossfadeEngine.setActiveTempFile(tempFile);
                                                prepareNextTrackForCrossfade();
                                            }

                                            schedular.schedule(() -> {
                                                isResumingSongFromAd = false;
                                                asyncExecutor.submit(() -> {
                                                    try {
                                                        int safeTargetVol = toSafeVlcVolume(originalVol);
                                                        int steps = 10;
                                                        for (int i = 1; i <= steps; i++) {
                                                            int currentVol = (int) (safeTargetVol * ((double) i / steps));
                                                            vlcPlayer.audio().setVolume(currentVol);
                                                            Thread.sleep(50);
                                                        }
                                                        vlcPlayer.audio().setVolume(safeTargetVol);
                                                        
                                                        Platform.runLater(() -> {
                                                            if (globalBottomBar != null && controlsUtil != null) {
                                                                Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                                                                if (volumeSlider != null) {
                                                                    volumeSlider.setValue(originalVol);
                                                                }
                                                            }
                                                        });
                                                    } catch (Exception e) {
                                                    }
                                                });
                                            }, 200, TimeUnit.MILLISECONDS);
                                        });
                                    } catch (Exception e) {
                                        e.printStackTrace();
                                        isResumingSongFromAd = false;
                                    }
                                });
                            } else if (NetworkMonitor.getInstance().isOnline()) {
                                AppLogger.log("[AdPlayer] Resuming from URL: " + track.getUrl());
                                int originalVol = Math.max(0, Math.min(100, (int) prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME)));
                                long savedTime = adPlayer.getSavedSongTime();
                                String startTimeOpt = ":start-time=" + (savedTime / 1000.0f);

                                vlcPlayer.audio().setVolume(0);
                                vlcPlayer.media().play(encodeMediaUrl(track.getUrl()), startTimeOpt);
                                vlcPlayer.audio().setVolume(0);

                                if (globalProgressSlider != null) {
                                    globalProgressSlider.setDisable(false);
                                    globalProgressSlider.setMouseTransparent(false);
                                }

                                if (crossfadeEngine != null) {
                                    crossfadeEngine.setActiveTempFile(null);
                                    prepareNextTrackForCrossfade();
                                }

                                schedular.schedule(() -> {
                                    isResumingSongFromAd = false;
                                    asyncExecutor.submit(() -> {
                                        try {
                                            int safeTargetVol = toSafeVlcVolume(originalVol);
                                            int steps = 10;
                                            for (int i = 1; i <= steps; i++) {
                                                int currentVol = (int) (safeTargetVol * ((double) i / steps));
                                                Platform.runLater(() -> {
                                                    try {
                                                        vlcPlayer.audio().setVolume(currentVol);
                                                    } catch (Exception ex) {
                                                    }
                                                });
                                                Thread.sleep(50);
                                            }
                                            Platform.runLater(() -> {
                                                try {
                                                    vlcPlayer.audio().setVolume(safeTargetVol);
                                                    if (globalBottomBar != null && controlsUtil != null) {
                                                        Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                                                        if (volumeSlider != null) {
                                                            volumeSlider.setValue(originalVol);
                                                        }
                                                    }
                                                } catch (Exception ex) {
                                                }
                                            });
                                        } catch (Exception e) {
                                        }
                                    });
                                }, 200, TimeUnit.MILLISECONDS);
                            } else {
                                isResumingSongFromAd = false;
                                AppLogger.log("[AdPlayer] Cannot resume — offline and no local file. Playing next.");
                                int musicVol = Math.max(0, Math.min(100, (int) prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME)));
                                AppLogger.log("[AdPlayer] Restoring music volume to: " + musicVol);
                                if (vlcPlayer != null && vlcPlayer.audio() != null) {
                                    vlcPlayer.audio().setVolume(toSafeVlcVolume(musicVol));
                                }
                                playNextTrack(globalAlbumHeading, globalTitleLabel,
                                        globalProgressSlider, null, null,
                                        globalControlsWrapper, globalBottomBar, null);
                            }
                        } else {
                            isResumingSongFromAd = false;
                            AppLogger.log("[AdPlayer] No track to resume. Playing next.");
                            // Restore music volume before playing next track
                            int musicVol = Math.max(0, Math.min(100, (int) prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME)));
                            AppLogger.log("[AdPlayer] Restoring music volume to: " + musicVol);
                            if (vlcPlayer != null && vlcPlayer.audio() != null) {
                                vlcPlayer.audio().setVolume(toSafeVlcVolume(musicVol));
                            }
                            if (globalBottomBar != null && controlsUtil != null) {
                                Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                                if (volumeSlider != null) {
                                    volumeSlider.setValue(musicVol);
                                }
                            }
                            playNextTrack(globalAlbumHeading, globalTitleLabel,
                                    globalProgressSlider, null, null,
                                    globalControlsWrapper, globalBottomBar, null);
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void onPlaybackError(Exception ex) {
                AppLogger.log("[AdPlayer] Playback error: " + ex.getMessage());
            }
        });

        if (crossfadeEngine != null) {
            adPlayer.setCrossfadeEngine(crossfadeEngine);
        }
        adPlayer.setAdVolumeProvider(this::getCurrentAdVolume);

        // 2. Fetch ads from server
        try {
            PlaylistApiService api = apiService;
            allAds = api.fetchAds();

            AppLogger.log("[PlayerController] Total ads = " + allAds.size());

            for (Ad ad : allAds) {
                AppLogger.log("==============");
                AppLogger.log("Campaign: " + ad.getCampaignName());
                AppLogger.log("ScheduleType: " + ad.getScheduleType());
                AppLogger.log("PlayTimes: " + ad.getPlayTimes());
                AppLogger.log("ActiveDays: " + ad.getActiveDays());
            }

            if (allAds != null && !allAds.isEmpty()) {
                OfflineCache.saveAdSchedule(allAds);
                AdDownloadManager.downloadAllAds(allAds);
            }

            if (allAds == null) {
                allAds = new ArrayList<>();
            }
            AppLogger.log("[AdSystem] Loaded " + allAds.size() + " ads");
        } catch (Exception e) {
            AppLogger.log("[AdSystem] Failed to load ads online, trying cache...");
            allAds = OfflineCache.loadAdSchedule();
            AppLogger.log("[AdSystem] Loaded " + allAds.size() + " ads from cache");
        }

        // 3. Create scheduler with listeners
        adScheduler = new AdScheduler(allAds, new AdScheduler.AdScheduleListener() {
            @Override
            public void onAdsReady(List<Ad> ads) {
                AppLogger.log("[AdScheduler] " + ads.size() + " ads due to play");
                // Queue them for playback
                if (adPlayer != null) {
                    adPlayer.queueAds(ads);
                }
            }

            @Override
            public void onScheduleError(Exception ex) {
                AppLogger.log("[AdScheduler] Error: " + ex.getMessage());
            }
        });

        // 4. Start the scheduler
        adScheduler.start();
    }

    private void syncAdsFromServer() throws Exception {

        if (!NetworkMonitor.getInstance().isOnline()) {
            AppLogger.log("[SYNC] Offline — skipping ad sync");
            return;
        }

        PlaylistApiService api = apiService;
        List<Ad> serverAds = api.fetchAds();

        if (serverAds != null) {
            allAds = new ArrayList<>(serverAds);
            if (adScheduler != null) {
                adScheduler.updateAds(allAds);
            }
            OfflineCache.saveAdSchedule(allAds);
            if (!allAds.isEmpty()) {
                AdDownloadManager.downloadAllAds(allAds);
            }
            AdDownloadManager.cleanupOrphanedAdFiles(allAds);
            AppLogger.log("[SYNC] Ads updated: " + allAds.size() + " ads");
        }
    }

    private void deleteSongFile(int id) {
        Set<Integer> defaultSongIds = apiService.fetchDefaultSequenceSongIds();
        if (defaultSongIds == null || defaultSongIds.isEmpty()) {
            AppLogger.log("[DELETE] Safety abort: Default sequence API returned empty/failed. Skipping deletion for song: " + id);
            return;
        }

        if (defaultSongIds.contains(id)) {
            AppLogger.log("[DELETE] Song " + id + " is part of Default sequence. Skipped physical deletion.");
            return;
        }

        File file = new File(SONGS_DIR, "song-" + id + ".dat");
        if (file.exists()) {
            AppLogger.log("[DELETE] Removing file for ID: " + id);
            file.delete();
        }
    }

    private void cleanupRemovedSequenceTracks(File genreDir, List<PlaylistTrack> validTracks) {
        // Obsolete in unified storage approach
    }

    private void hideDropdown(VBox dropdownCard) {
        dropdownCard.setVisible(false);
        dropdownCard.setManaged(false);
    }

    private int countExistingSongFiles(Set<Integer> validIds) {
        int c = 0;
        for (Integer id : validIds) {
            File f = new File(SONGS_DIR, "song-" + id + ".dat");
            if (f.exists()) {
                if (f.length() > 10_000) {
                    c++;
                } else {
                    AppLogger.log("[PlayerController] Deleting incomplete file: " + f.getName() + " (" + f.length() + " bytes)");
                    f.delete();
                }
            }
        }
        return c;
    }

    private int countExistingDownloadedFiles(File root) {
        if (root == null || !root.exists())
            return 0;
        int count = 0;
        File[] files = root.listFiles();
        if (files == null)
            return 0;
        for (File f : files) {
            if (f.isDirectory()) {
                // skip directories in unified approach
            } else {
                String name = f.getName();
                if (name.startsWith("song-") && name.endsWith(".dat")) {
                    if (f.length() > 10_000) {
                        count++;
                    } else {
                        AppLogger.log("[PlayerController] Deleting incomplete file: " + f.getName() + " (" + f.length() + " bytes)");
                        f.delete();
                    }
                }
            }
        }
        return count;
    }

    private void recomputeGlobalCountAndUpdateUI(boolean isIncremental) {
        if (isIncremental) {
            int newTotal = totalDownloadedCounter.incrementAndGet();
            Platform.runLater(() -> {
                albumUtil.setSongCount(newTotal);
            });
            return;
        }

        File baseDir = new File(SONGS_DIR);
        if (!baseDir.exists()) {
            boolean created = baseDir.mkdirs();
            AppLogger.log("[PlayerController] Base dir created: " + created);
        }

        baseDir.setWritable(true, false);
        baseDir.setReadable(true, false);
        baseDir.setExecutable(true, false);

        int globalExisting = countExistingDownloadedFiles(baseDir);
        
        totalDownloadedCounter.set(globalExisting);
        Platform.runLater(() -> {
            albumUtil.setSongCount(globalExisting);
        });
    }

    private Button getBigPlayButton(HBox controlsWrapper) {
        try {
            return (Button) ((StackPane) controlsWrapper.getChildren().get(1)).getChildren().get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private void updatePlayButtonState(HBox controlsWrapper) {
        Button bigPlayBtn = getBigPlayButton(controlsWrapper);
        if (bigPlayBtn == null)
            return;

        // We now support streaming fallback, so the play button should always be
        // enabled
        Platform.runLater(() -> bigPlayBtn.setDisable(false));
    }

    private void setGenreSwitchEnabled(boolean enabled) {
        if (playlistPill != null) {
            Platform.runLater(() -> playlistPill.setDisable(!enabled));
        }
        if (playlistDropdownCard != null) {
            Platform.runLater(() -> playlistDropdownCard.setDisable(!enabled));
        }
    }

    private void reorderTracksBySequence(List<PlaylistTrack> tracksToReorder, List<Integer> sequence) {
        if (sequence == null || sequence.isEmpty()) {
            java.util.Collections.shuffle(tracksToReorder);
            return;
        }

        // 1. Map ID to Track
        java.util.Map<Integer, PlaylistTrack> idToTrack = new java.util.HashMap<>();
        for (PlaylistTrack t : tracksToReorder) {
            idToTrack.put(t.getId(), t);
        }

        // 2. Reconstruct queue exactly as sequence specifies (allowing duplicates)
        List<PlaylistTrack> reordered = new ArrayList<>();
        java.util.Set<Integer> handledIds = new java.util.HashSet<>();

        for (Integer id : sequence) {
            PlaylistTrack t = idToTrack.get(id);
            if (t != null) {
                reordered.add(t);
                handledIds.add(id);
            }
        }

        // 3. Add any leftovers (e.g. if sequence was missing something)
        for (PlaylistTrack t : tracksToReorder) {
            if (!handledIds.contains(t.getId())) {
                reordered.add(t);
            }
        }

        tracksToReorder.clear();
        tracksToReorder.addAll(reordered);
    }

    private void loadPlaylistAndStart(String playlistName,
            Label albumHeading,
            Label titleLabel,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            HBox bottomBar,
            Label downloadLabel,
            boolean autoPlay) throws URISyntaxException {

        stopPlayback(progressSlider, leftTime, rightTime, controlsWrapper, downloadLabel);

        playQueue.clear();
        lastServerIds.clear();
        lastSequenceSignature = null;
        currentTrackIndex = 0;
        isFirstTrackStarted = false;

        try {
            asyncExecutor.submit(() -> {
                try {
                    PlaylistApiService playlistApiService = apiService;

                    // ✅ STEP 1: Fetch both tracks AND download sequence
                    List<PlaylistTrack> fetchedTracks = playlistApiService.fetchTracksForGenre(playlistName);
                    List<Integer> downloadSeq = playlistApiService.fetchDownloadSequenceForGenre(playlistName);
                    lastSequenceSignature = playlistApiService.fetchSequenceSignature(playlistName);
                    if (fetchedTracks != null) {
                        lastServerIds = fetchedTracks.stream()
                                .map(PlaylistTrack::getId)
                                .distinct()
                                .sorted()
                                .collect(Collectors.toList());
                    }

                    if (downloadSeq == null)
                        downloadSeq = new ArrayList<>();

                    final List<Integer> finalDownloadSeq = downloadSeq;

                    Platform.runLater(() -> {
                        currentDownloadSequence = new ArrayList<>(finalDownloadSeq);

                        // ✅ STEP 2: KEY FIX - Reorder playQueue to match downloadSequence
                        // This ensures first songs in queue are the first ones being downloaded
                        if (fetchedTracks != null && !fetchedTracks.isEmpty()) {
                            for (PlaylistTrack t : fetchedTracks) {
                                idToStyleMap.put(t.getId(), t.getFolderTitle());
                            }
                            playQueue.addAll(fetchedTracks);
                            reorderTracksBySequence(playQueue, currentDownloadSequence);
                        }

                        recomputeGlobalCountAndUpdateUI(false);

                        if (downloadManager != null) {
                            downloadManager.stop();
                            downloadManager = null;
                        }

                        // Set first image AFTER reordering queue
                        if (!playQueue.isEmpty() && albumImageView != null) {
                            String firstImgUrl = playQueue.get(0).getAlbumImageUrl();
                            if (firstImgUrl != null && !firstImgUrl.trim().isEmpty()) {
                                if (!firstImgUrl.equals(currentAlbumImgUrl)) {
                                    currentAlbumImgUrl = firstImgUrl;
                                    Platform.runLater(() -> albumImageView.setImage(defaultAlbumImage));
                                    asyncExecutor.submit(() -> {
                                        try {
                                            Image image = com.musicplayer.scamusica.util.ImageCache.getImage(firstImgUrl);
                                            Platform.runLater(() -> {
                                                if (image != null) {
                                                    albumImageView.setImage(image);
                                                }
                                            });
                                        } catch (Exception ignored) {
                                        }
                                    });
                                }
                            } else {
                                currentAlbumImgUrl = null;
                                Platform.runLater(() -> albumImageView.setImage(defaultAlbumImage));
                            }
                        }

                        Set<Integer> validIds = new HashSet<>(finalDownloadSeq);
                        currentGenreTotalFiles = validIds.size();

                        int existingInGenre = countExistingSongFiles(validIds);
                        currentGenreDownloadedCount.set(existingInGenre);

                        updateGenreDownloadLabel(downloadLabel);

                        updatePlayButtonState(controlsWrapper);

                        boolean needDownload = false;
                        if (finalDownloadSeq.isEmpty()) {
                            needDownload = false;
                        } else {
                            for (Integer id : finalDownloadSeq) {
                                File candidate = new File(SONGS_DIR, "song-" + id + ".dat");
                                if (candidate.exists() && candidate.length() <= 10_000) {
                                    AppLogger.log("[PlayerController] Deleting incomplete file during sequence check: " + candidate.getName() + " (" + candidate.length() + " bytes)");
                                    candidate.delete();
                                }
                                if (!candidate.exists() || candidate.length() <= 10_000) {
                                    needDownload = true;
                                }
                            }
                        }

                        setGenreSwitchEnabled(true);

                        if (!finalDownloadSeq.isEmpty()) {
                downloadManager = new DownloadManager(SONGS_DIR,
                        new DownloadManager.DownloadListener() {
                            @Override
                            public void onDownloadStarted(int songId, File outputFile) {
                                currentFileProgressFraction = 0.0;

                                updatePlayButtonState(controlsWrapper);

                                if (downloadLabel != null) {
                                    Platform.runLater(() -> {
                                        try {
                                            downloadLabel.textProperty().unbind();
                                        } catch (Exception ignored) {
                                        }
                                        updateGenreDownloadLabel(downloadLabel);
                                    });
                                }
                            }

                            private long lastProgressUpdateTime = 0;

                            @Override
                            public void onDownloadProgress(int songId, long bytesDownloaded, long contentLength) {
                                double frac = 0.0;
                                if (contentLength > 0) {
                                    frac = ((double) bytesDownloaded) / ((double) contentLength);
                                    if (frac < 0.0)
                                        frac = 0.0;
                                    if (frac > 1.0)
                                        frac = 1.0;
                                } else {
                                    frac = Math.min(1.0, bytesDownloaded / (1024.0 * 200));
                                }
                                currentFileProgressFraction = frac;

                                long now = System.currentTimeMillis();
                                if (now - lastProgressUpdateTime > 200 || frac >= 1.0) {
                                    lastProgressUpdateTime = now;
                                    updateGenreDownloadLabel(downloadLabel);
                                }
                            }

                            // @Override
                            // public void onDownloadCompleted(int songId, File outputFile) {
                            //
                            // recomputeGlobalCountAndUpdateUI();
                            //
                            // Platform.runLater(() -> {
                            //
                            // int newGenreCount = countExistingInGenreFolder(genreFolderPath);
                            // currentGenreDownloadedCount.set(newGenreCount);
                            //
                            // currentFileProgressFraction = 0.0;
                            //
                            // updateGenreDownloadLabel(downloadLabel);
                            // updatePlayButtonState(controlsWrapper);
                            // AppLogger.log("[AUTO-PLAY] Downloaded count: " + newGenreCount);
                            // if (newGenreCount >= 2) {
                            // if (!vlcPlayer.status().isPlaying() && !userPaused) {
                            // try {
                            // AppLogger.log("[AutoPlay] 2 songs downloaded. Starting playback." +
                            // "..");
                            // playTrack(
                            // albumHeading,
                            // titleLabel,
                            // progressSlider,
                            // leftTime,
                            // rightTime,
                            // controlsWrapper,
                            // bottomBar,
                            // downloadLabel,
                            // true
                            // );
                            // } catch (URISyntaxException e) {
                            // e.printStackTrace();
                            // }
                            // }
                            // }
                            // });
                            // }

                            @Override
                            public void onDownloadCompleted(int songId, File outputFile) {
                                asyncExecutor.submit(() -> {
                                    recomputeGlobalCountAndUpdateUI(true);
                                    int newGenreCount = countExistingSongFiles(new HashSet<>(currentDownloadSequence));
                                    currentGenreDownloadedCount.set(newGenreCount);

                                    Platform.runLater(() -> {
                                        currentFileProgressFraction = 0.0;
                                        updateGenreDownloadLabel(downloadLabel);
                                        updatePlayButtonState(controlsWrapper);
                                        AppLogger.log(
                                                "[AUTO-PLAY] Downloaded: " + newGenreCount + "/" + currentGenreTotalFiles);

                                        if (vlcPlayer != null && !vlcPlayer.status().isPlaying() && !userPaused) {
                                            if (consecutiveErrorCount > 3 || newGenreCount >= 1) {
                                                try {
                                                    AppLogger.log("[AUTO-PLAY] Resuming playback after downloads.");
                                                    consecutiveErrorCount = 0;
                                                    playTrack(
                                                            albumHeading,
                                                            titleLabel,
                                                            progressSlider,
                                                            leftTime,
                                                            rightTime,
                                                            controlsWrapper,
                                                            bottomBar,
                                                            downloadLabel,
                                                            true
                                                    );
                                                } catch (Exception e) {
                                                    e.printStackTrace();
                                                }
                                            }
                                        }
                                    });
                                });
                            }

                            @Override
                            public void onDownloadSkipped(int songId, File existingFile) {
                                asyncExecutor.submit(() -> {
                                    // Already accounted for during initial countExistingSongFiles scan
                                    Platform.runLater(() -> {
                                        updateGenreDownloadLabel(downloadLabel);
                                        updatePlayButtonState(controlsWrapper);
                                    });
                                });
                            }

                            @Override
                            public void onDownloadFailed(int songId, Exception ex) {
                                AppLogger.log(
                                        "[PlayerController] Download failed id=" + songId + " -> " + ex.getMessage());
                                currentFileProgressFraction = 0.0;
                                updateGenreDownloadLabel(downloadLabel);
                            }

                            @Override
                            public void onAllDownloadsFinished() {
                                AppLogger.log("[PlayerController] All downloads finished for genre: " + playlistName);
                                asyncExecutor.submit(() -> {
                                    Platform.runLater(() -> {
                                        setGenreSwitchEnabled(true);
                                        updatePlayButtonState(controlsWrapper);
                                    });
                                });
                            }

                            @Override
                            public void onCancelled() {
                                AppLogger.log("[PlayerController] Downloads cancelled for genre: " + playlistName);
                                asyncExecutor.submit(() -> {
                                    Platform.runLater(() -> {
                                        setGenreSwitchEnabled(true);
                                        updatePlayButtonState(controlsWrapper);
                                    });
                                });
                            }
                        });

                downloadManager.start();
                synchronized (playQueue) {
                    for (PlaylistTrack pt : playQueue) {
                        if (pt != null && pt.getId() != null && pt.getUrl() != null) {
                            downloadManager.registerFallbackUrl(pt.getId(), pt.getUrl());
                        }
                    }
                }
                for (Integer id : finalDownloadSeq) {
                    downloadManager.queueDownload(id);
                }
            } else {
                currentFileProgressFraction = 0.0;
                updateGenreDownloadLabel(downloadLabel);
                setGenreSwitchEnabled(true);
                updatePlayButtonState(controlsWrapper);
            }

            albumHeading.textProperty().bind(LanguageManager.createStringBinding("label.loading"));
            if (!playQueue.isEmpty()) {
                isFirstTrackStarted = true;

                int savedTrackId = prefs.getInt(PREF_RESUME_TRACK_ID, -1);
                if (savedTrackId != -1) {
                    for (int i = 0; i < playQueue.size(); i++) {
                        if (Objects.equals(playQueue.get(i).getId(), savedTrackId)) {
                            currentTrackIndex = i;
                            AppLogger.log("[PlayerController] Resuming from saved track index: " + currentTrackIndex);
                            break;
                        }
                    }
                    prefs.remove(PREF_RESUME_TRACK_ID);
                }

                try {
                    playTrack(
                            albumHeading,
                            titleLabel,
                            progressSlider,
                            leftTime,
                            rightTime,
                            controlsWrapper,
                            bottomBar,
                            downloadLabel,
                            autoPlay);
                } catch (Exception ex) {
                    ex.printStackTrace();
                }
            } else {
                albumHeading.textProperty().bind(LanguageManager.createStringBinding("label.noSong"));
            }

                    }); // Close Platform.runLater
                } catch (Exception e) {
                    e.printStackTrace();
                    Platform.runLater(() -> {
                        setGenreSwitchEnabled(true);
                        updatePlayButtonState(controlsWrapper);
                    });
                }
            }); // Close asyncExecutor
        } catch (Exception e) {
            e.printStackTrace();
            setGenreSwitchEnabled(true);
            updatePlayButtonState(controlsWrapper);
        }
    }

    private void updateGenreDownloadLabel(Label downloadLabel) {
        if (downloadLabel == null)
            return;

        double percent = 0.0;
        if (currentGenreTotalFiles <= 0) {
            percent = 100.0;
        } else {
            double completed = currentGenreDownloadedCount.get();
            double frac = currentFileProgressFraction;
            percent = ((completed + frac) / (double) currentGenreTotalFiles) * 100.0;
            if (percent < 0.0)
                percent = 0.0;
            if (percent > 100.0)
                percent = 100.0;
        }

        final String text = String.format("%.0f%% %s (%d/%d)", percent, LanguageManager.createStringBinding("label" +
                ".download").get(),
                currentGenreDownloadedCount.get(), currentGenreTotalFiles);

        boolean isDone = (currentGenreDownloadedCount.get() == currentGenreTotalFiles
                && currentGenreTotalFiles > 0);

        Platform.runLater(() -> {
            try {
                downloadLabel.textProperty().unbind();
            } catch (Exception ignored) {
            }
            downloadLabel.setText(text);

            if (isDone) {
                downloadLabel.setStyle("-fx-text-fill: #22c55e;"); // green
            } else {
                downloadLabel.setStyle("-fx-text-fill: #ef4444;"); // red
            }
        });
    }

    private void playTrack(Label albumHeading,
            Label titleLabel,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            HBox bottomBar,
            Label downloadLabel,
            boolean autoPlay) throws URISyntaxException {

        PlaylistTrack track;
        synchronized (playQueue) {
            if (playQueue.isEmpty())
                return;

            if (currentTrackIndex < 0 || currentTrackIndex >= playQueue.size()) {
                stopPlayback(progressSlider, leftTime, rightTime, controlsWrapper, downloadLabel);
                return;
            }

            track = playQueue.get(currentTrackIndex);
        }
        // New Code for generating the file
        PlaybackHistoryLogger.logSong(track);
        // New Code for generating the file
        AppLogger.log("[PLAYER][PLAY] " + track.getTitle() + " (ID: " + track.getId() + ")");

        // if (albumImageView != null) {
        // String albumImgUrl = track.getAlbumImageUrl();
        // if (albumImgUrl != null && !albumImgUrl.trim().isEmpty()) {
        // try {
        // albumImageView.setImage(new Image(albumImgUrl, true));
        // } catch (Exception ex) {
        // ex.printStackTrace();
        // }
        // }
        // }

        if (albumImageView != null) {
            String albumImgUrl = track.getAlbumImageUrl();
            if (albumImgUrl != null && !albumImgUrl.trim().isEmpty()) {
                if (!albumImgUrl.equals(currentAlbumImgUrl)) {
                    currentAlbumImgUrl = albumImgUrl;
                    Platform.runLater(() -> albumImageView.setImage(defaultAlbumImage));
                    asyncExecutor.submit(() -> {
                        try {
                            Image image = com.musicplayer.scamusica.util.ImageCache.getImage(albumImgUrl);
                            Platform.runLater(() -> {
                                if (image != null) {
                                    albumImageView.setImage(image);
                                }
                            });
                        } catch (Exception ex) {
                            ex.printStackTrace();
                        }
                    });
                }
            } else {
                currentAlbumImgUrl = null;
                Platform.runLater(() -> albumImageView.setImage(defaultAlbumImage));
            }
        }

        String folderTitle = track.getFolderTitle();
        if (folderTitle != null && !folderTitle.trim().isEmpty()) {
            albumHeading.textProperty().unbind();
            albumHeading.setText(folderTitle);
        } else {
            albumHeading.textProperty().bind(LanguageManager.createStringBinding("label.unknownFolder"));
        }

        titleLabel.setText(track.getTitle());

        if (crossfadeEngine != null) {
            crossfadeEngine.cancelCrossfade(true);
        }

        if (vlcPlayer != null && vlcPlayer.status().isPlaying()) {
            try {
                vlcPlayer.controls().pause();
            } catch (Exception ignored) {
            }
        }

        String safeUrl = encodeMediaUrl(track.getUrl());

        if (!safeUrl.contains(".mp3")) {
            safeUrl += "?ext=.mp3";
        }

        AppLogger.log("FIXED MEDIA URL = " + safeUrl);

        try {
            File encryptedFile = new File(SONGS_DIR, "song-" + track.getId() + ".dat");

            AppLogger.log("Encrypted file path: " + encryptedFile.getAbsolutePath());
            AppLogger.log("File exists: " + encryptedFile.exists());

            if (!encryptedFile.exists() && !NetworkMonitor.getInstance().isOnline()) {
                AppLogger.log(
                        "[PLAYER] Offline and file doesn't exist for song-" + track.getId() + ", skipping to next.");
                
                consecutiveErrorCount++;
                if (consecutiveErrorCount > 3) {
                    AppLogger.log("[PLAYER] Too many offline skips. Stopping loop.");
                    return;
                }

                schedular.schedule(() -> {
                    Platform.runLater(() -> {
                        try {
                            playNextTrack(albumHeading, titleLabel, progressSlider,
                                    leftTime, rightTime, controlsWrapper, bottomBar, downloadLabel);
                        } catch (Exception ex) {
                            ex.printStackTrace();
                        }
                    });
                }, 2000, java.util.concurrent.TimeUnit.MILLISECONDS);
                return;
            }

            if (encryptedFile.exists() && encryptedFile.length() <= 10_000) {
                AppLogger.log("[PLAYER] Deleting corrupted/incomplete file before playback for song-" + track.getId() + " (" + encryptedFile.length() + " bytes)");
                encryptedFile.delete();
                if (downloadManager != null) {
                    if (track.getUrl() != null) {
                        downloadManager.registerFallbackUrl(track.getId(), track.getUrl());
                    }
                    downloadManager.queueDownload(track.getId());
                }
            }

            if (encryptedFile.exists() && encryptedFile.length() > 10_000) {
                AppLogger.log("[PLAYER] Playing from local file: " + encryptedFile.getAbsolutePath());
                final String fallbackUrl = safeUrl;
                asyncExecutor.submit(() -> {
                    int originalPriority = Thread.currentThread().getPriority();
                    Thread.currentThread().setPriority(Thread.MAX_PRIORITY);
                    try {
                        cleanupTempFile();
                        File tempFile = decryptToTemp(encryptedFile);
                        synchronized (PlayerController.this) {
                            currentTempFile = tempFile;
                        }
                        String localUrl = tempFile.toURI().toString();

                        if (!localUrl.contains(".mp3")) {
                            localUrl += "?ext=.mp3";
                        }

                        final String finalUrl = localUrl;

                        Platform.runLater(() -> {
                            if (isSequenceFadeInPending && vlcPlayer != null) {
                                try {
                                    vlcPlayer.audio().setVolume(0);
                                } catch (Exception ignored) {}
                            }
                            long savedTime = prefs.getLong(PREF_RESUME_TIME, 0);
                            if (savedTime > 0) {
                                AppLogger.log("[PLAYER] Resuming from saved time: " + savedTime);
                                prefs.remove(PREF_RESUME_TIME);
                                String startTimeOpt = ":start-time=" + (savedTime / 1000);
                                vlcPlayer.media().play(tempFile.getAbsolutePath(), startTimeOpt);
                            } else {
                                vlcPlayer.media().play(tempFile.getAbsolutePath());
                            }
                            if (crossfadeEngine != null) {
                                crossfadeEngine.setActiveTempFile(tempFile);
                            }
                            prepareNextTrackForCrossfade();
                            if (!vlcHandlersAttached) {

                                attachVlcHandlers(
                                        albumHeading,
                                        titleLabel,
                                        progressSlider,
                                        leftTime,
                                        rightTime,
                                        controlsWrapper,
                                        bottomBar,
                                        downloadLabel,
                                        autoPlay);

                                vlcHandlersAttached = true;
                            }
                        });

                    } catch (Exception e) {
                        AppLogger.log("[PLAYER] Decryption failed for song-" + track.getId()
                                + ", file corrupted. Deleting and streaming from URL. Error: " + e.getMessage());
                        encryptedFile.delete();

                        if (NetworkMonitor.getInstance().isOnline()) {
                            Platform.runLater(() -> {
                                AppLogger.log("[PLAYER] Falling back to stream: " + fallbackUrl);
                                long savedTime = prefs.getLong(PREF_RESUME_TIME, 0);
                                if (savedTime > 0) {
                                    AppLogger.log("[PLAYER] Resuming stream from saved time: " + savedTime);
                                    prefs.remove(PREF_RESUME_TIME);
                                    String startTimeOpt = ":start-time=" + (savedTime / 1000);
                                    vlcPlayer.media().play(fallbackUrl, startTimeOpt);
                                } else {
                                    vlcPlayer.media().play(fallbackUrl);
                                }
                                if (!vlcHandlersAttached) {
                                    attachVlcHandlers(albumHeading, titleLabel, progressSlider,
                                            leftTime, rightTime, controlsWrapper, bottomBar, downloadLabel, autoPlay);
                                    vlcHandlersAttached = true;
                                }
                            });
                        } else {
                            AppLogger.log("[PLAYER] Offline — cannot stream fallback for song-" + track.getId()
                                    + ", skipping to next.");
                            
                            consecutiveErrorCount++;
                            if (consecutiveErrorCount > 3) {
                                AppLogger.log("[PLAYER] Too many offline decryption skips. Stopping loop.");
                                return;
                            }

                            schedular.schedule(() -> {
                                Platform.runLater(() -> {
                                    try {
                                        playNextTrack(albumHeading, titleLabel, progressSlider,
                                                leftTime, rightTime, controlsWrapper, bottomBar, downloadLabel);
                                    } catch (Exception ex) {
                                        ex.printStackTrace();
                                    }
                                });
                            }, 2000, java.util.concurrent.TimeUnit.MILLISECONDS);
                        }
                    } finally {
                        Thread.currentThread().setPriority(originalPriority);
                    }
                });

                return;
            }

        } catch (Exception e) {
            e.printStackTrace();
        }

        AppLogger.log("[PLAYER] Streaming from URL: " + safeUrl);

        long savedTime = prefs.getLong(PREF_RESUME_TIME, 0);
        if (savedTime > 0) {
            AppLogger.log("[PLAYER] Resuming from saved time: " + savedTime);
            prefs.remove(PREF_RESUME_TIME);
            String startTimeOpt = ":start-time=" + (savedTime / 1000);
            vlcPlayer.media().play(safeUrl, startTimeOpt);
        } else {
            vlcPlayer.media().play(safeUrl);
        }
        if (crossfadeEngine != null) {
            crossfadeEngine.setActiveTempFile(null);
        }
        prepareNextTrackForCrossfade();

        if (!vlcHandlersAttached) {

            attachVlcHandlers(
                    albumHeading,
                    titleLabel,
                    progressSlider,
                    leftTime,
                    rightTime,
                    controlsWrapper,
                    bottomBar,
                    downloadLabel,
                    autoPlay);

            vlcHandlersAttached = true;
        }
    }

    private void attachVlcHandlers(
            Label albumHeading,
            Label titleLabel,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            HBox bottomBar,
            Label downloadLabel,
            boolean autoPlay) {

        if (currentVlcListener != null) {
            return;
        }

        currentVlcListener = new MediaPlayerEventAdapter() {
            private long lastTimeChangedMillis = 0;

            @Override
            public void playing(MediaPlayer mediaPlayer) {
                consecutiveErrorCount = 0;
                // Early return on VLC thread if crossfading or if not active player
                if (crossfadeEngine != null && (crossfadeEngine.isCrossfading() || mediaPlayer != crossfadeEngine.getActivePlayer())) {
                    return;
                }
                Platform.runLater(() -> {
                    FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);
                    if (bigIcon != null) {
                        bigIcon.setIconLiteral("fas-pause");
                    }
                    // ✅ VU Meter start
                    if (ledVuMeter != null) {
                        ledVuMeter.start();
                    }
                    // ✅ Enforce correct music volume when a song starts playing
                    // (not during ad playback, resume transition, or active crossfade)
                    if (crossfadeEngine != null && (crossfadeEngine.isCrossfading() || mediaPlayer != crossfadeEngine.getActivePlayer())) {
                        return;
                    }
                    if (isResumingSongFromAd || (adPlayer != null && (adPlayer.isPlayingAd() || adPlayer.isSongPausedForAds()))) {
                        return;
                    }
                    int musicVol = Math.max(0, Math.min(100, (int) prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME)));
                    if (isSequenceFadeInPending) {
                        isSequenceFadeInPending = false;
                        final int expectedVlcVol = toSafeVlcVolume(musicVol);
                        try {
                            mediaPlayer.audio().setVolume(0);
                        } catch (Exception ignored) {}
                        Thread fadeInThread = new Thread(() -> {
                            try {
                                int steps = 20;
                                for (int i = 1; i <= steps; i++) {
                                    int vol = (int) Math.round(expectedVlcVol * ((double) i / steps));
                                    mediaPlayer.audio().setVolume(vol);
                                    Thread.sleep(60);
                                }
                                if (crossfadeEngine != null) {
                                    crossfadeEngine.setTargetVolume(musicVol);
                                }
                            } catch (Exception ignored) {}
                        }, "Sequence-FadeIn-Thread");
                        fadeInThread.setDaemon(true);
                        fadeInThread.start();
                        return;
                    }
                    if (asyncExecutor != null) {
                        asyncExecutor.submit(() -> {
                            try {
                                Thread.sleep(500); // Give VLC time to initialize audio
                                if (crossfadeEngine != null && (crossfadeEngine.isCrossfading() || mediaPlayer != crossfadeEngine.getActivePlayer())) {
                                    return;
                                }
                                if (isResumingSongFromAd || (adPlayer != null && (adPlayer.isPlayingAd() || adPlayer.isSongPausedForAds()))) {
                                    return;
                                }
                                int expectedVlcVol = toSafeVlcVolume(musicVol);
                                int currentVlcVol = mediaPlayer.audio().volume();
                                if (currentVlcVol < 0 || Math.abs(currentVlcVol - expectedVlcVol) > 2) {
                                    AppLogger.log("[PLAYER] Volume drift detected (VLC=" + currentVlcVol 
                                        + ", expected=" + expectedVlcVol + "), correcting");
                                    mediaPlayer.audio().setVolume(expectedVlcVol);
                                }
                            } catch (Exception ignored) {}
                        });
                    }
                });
            }

            @Override
            public void paused(MediaPlayer mediaPlayer) {
                if (isResumingSongFromAd || (adPlayer != null && (adPlayer.isPlayingAd() || adPlayer.isSongPausedForAds()))) {
                    return;
                }
                if (crossfadeEngine != null && (crossfadeEngine.isCrossfading() || mediaPlayer != crossfadeEngine.getActivePlayer())) {
                    return;
                }
                Platform.runLater(() -> {
                    FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);
                    if (bigIcon != null) {
                        bigIcon.setIconLiteral("fas-play");
                    }
                    // ✅ VU Meter stop
                    if (ledVuMeter != null) {
                        ledVuMeter.stop();
                    }
                });
            }

            @Override
            public void stopped(MediaPlayer mediaPlayer) {
                if (crossfadeEngine != null && (crossfadeEngine.isCrossfading() || mediaPlayer != crossfadeEngine.getActivePlayer())) {
                    return;
                }
                if (isResumingSongFromAd || (adPlayer != null && (adPlayer.isPlayingAd() || adPlayer.isSongPausedForAds()))) {
                    return;
                }
                Platform.runLater(() -> {
                    FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);
                    if (bigIcon != null) {
                        bigIcon.setIconLiteral("fas-play");
                    }
                    // ✅ VU Meter stop
                    if (ledVuMeter != null) {
                        ledVuMeter.stop();
                    }
                });
            }

            @Override
            public void timeChanged(MediaPlayer mediaPlayer, long newTime) {
                if (crossfadeEngine != null && mediaPlayer != crossfadeEngine.getActivePlayer()) {
                    return;
                }
                long now = System.currentTimeMillis();
                if (now - lastTimeChangedMillis < 250)
                    return; // Throttle to 250ms
                lastTimeChangedMillis = now;

                boolean isAdActive = isResumingSongFromAd || (adPlayer != null && (adPlayer.isPlayingAd() || adPlayer.isSongPausedForAds()));

                Platform.runLater(() -> {

                    long duration = mediaPlayer.status().length();

                    if (duration > 0) {

                        double progress = (double) newTime / duration;

                        progressSlider.setValue(progress * 100);

                        leftTime.setText(formatTime(newTime / 1000));

                        rightTime.setText("-" + formatTime((duration - newTime) / 1000));
                    }
                    if (ledVuMeter != null && vlcPlayer != null) {
                        int vol = (int) prefs.getDouble(PREF_VOLUME, 85.0); // Use cached!
                        if (vol <= 0) {
                            ledVuMeter.setManualLevel(0f);
                        } else {
                            float volFactor = vol / 100.0f;
                            float minLevel = 0.25f * volFactor;
                            float maxLevel = volFactor;
                            float sim = minLevel + (float) (Math.random() * (maxLevel - minLevel));
                            ledVuMeter.setManualLevel(sim);
                        }
                    }
                });

                // ONLY trigger crossfade when regular song is playing, NEVER during ads or resume transition!
                if (!isAdActive && crossfadeEngine != null) {
                    long duration = mediaPlayer.status().length();
                    crossfadeEngine.checkAndTriggerCrossfade(newTime, duration);
                }
            }

            @Override
            public void finished(MediaPlayer mediaPlayer) {

                if (isResumingSongFromAd || (adPlayer != null && (adPlayer.isPlayingAd() || adPlayer.isSongPausedForAds()))) {
                    AppLogger.log("[PLAYER] Media finished but ad or resume is active, ignoring");
                    return;
                }

                if (crossfadeEngine != null) {
                    if (crossfadeEngine.isCrossfading()) {
                        AppLogger.log("[PLAYER] Song finished during active crossfade, ignoring finished event");
                        return;
                    }
                    if (mediaPlayer != crossfadeEngine.getActivePlayer()) {
                        AppLogger.log("[PLAYER] Non-active player finished, ignoring");
                        return;
                    }
                }

                Platform.runLater(() -> {
                    cleanupTempFile();
                    try {

                        AppLogger.log("[PLAYER] Song finished, playing next track");

                        playNextTrack(
                                albumHeading,
                                titleLabel,
                                progressSlider,
                                leftTime,
                                rightTime,
                                controlsWrapper,
                                bottomBar,
                                downloadLabel);

                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void error(MediaPlayer mediaPlayer) {
                if (crossfadeEngine != null && mediaPlayer != crossfadeEngine.getActivePlayer()) {
                    return;
                }
                if (isResumingSongFromAd || (adPlayer != null && (adPlayer.isPlayingAd() || adPlayer.isSongPausedForAds()))) {
                    return;
                }
                AppLogger.log("[PLAYER] VLC encountered an error during playback (skipped API DB log).");
                
                consecutiveErrorCount++;
                if (consecutiveErrorCount > 3) {
                    AppLogger.log("[PLAYER] Too many streaming errors. Stopping playback to wait for downloads.");
                    return;
                }
                
                // Play next track on error to avoid getting stuck
                schedular.schedule(() -> {
                    Platform.runLater(() -> {
                        try {
                            playNextTrack(albumHeading, titleLabel, progressSlider, leftTime, rightTime, controlsWrapper, bottomBar, downloadLabel);
                        } catch (Exception e) {}
                    });
                }, 2000, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        };
        if (crossfadeEngine != null) {
            crossfadeEngine.getActivePlayer().events().addMediaPlayerEventListener(currentVlcListener);
            crossfadeEngine.getStandbyPlayer().events().addMediaPlayerEventListener(currentVlcListener);
        } else {
            vlcPlayer.events().addMediaPlayerEventListener(currentVlcListener);
        }
    }

    private void playNextTrack(Label albumHeading,
            Label titleLabel,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            HBox bottomBar,
            Label downloadLabel) throws URISyntaxException {

        if (crossfadeEngine != null) {
            crossfadeEngine.cancelCrossfade(true);
        }
        currentTrackIndex++;
        AppLogger.log("[PLAYER] Next track index: " + currentTrackIndex);
        synchronized (playQueue) {
            if (currentTrackIndex >= playQueue.size()) {
                AppLogger.log("[PlayerController] All tracks finished. Reordering sequence and looping...");
                reorderTracksBySequence(playQueue, currentDownloadSequence);
                currentTrackIndex = 0;
            }
        }

        playTrack(
                albumHeading,
                titleLabel,
                progressSlider,
                leftTime,
                rightTime,
                controlsWrapper,
                bottomBar,
                downloadLabel,
                true);
    }

    private void setupBigPlayBehaviour(Label albumHeading,
            Label titleLabel,
            HBox controlsWrapper,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox bottomBar,
            Label downloadLabel) {

        Button bigPlayBtn;
        StackPane playContainer;
        try {
            playContainer = (StackPane) controlsWrapper.getChildren().get(1);
            bigPlayBtn = (Button) playContainer.getChildren().get(0);
        } catch (Exception e) {
            return;
        }

        FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);

        if (bigPlayBtn == null || bigIcon == null) {
            return;
        }

        javafx.event.EventHandler<javafx.scene.input.MouseEvent> clickHandler = e -> {
            e.consume();
            boolean shouldRestart = false;
            synchronized (playQueue) {
                if (playQueue.isEmpty()) {
                    return;
                }

                if (vlcPlayer == null || currentTrackIndex >= playQueue.size() || currentTrackIndex < 0) {
                    currentTrackIndex = 0;
                    shouldRestart = true;
                }
            }

            if (shouldRestart) {
                try {
                    playTrack(
                            albumHeading,
                            titleLabel,
                            progressSlider,
                            leftTime,
                            rightTime,
                            controlsWrapper,
                            bottomBar,
                            downloadLabel,
                            true);
                } catch (URISyntaxException ex) {
                    throw new RuntimeException(ex);
                }
                return;
            }

            if (vlcPlayer.status().isPlaying()) {
                if (crossfadeEngine != null) {
                    crossfadeEngine.cancelCrossfade();
                }
                vlcPlayer.controls().pause();
                userPaused = true;
                bigIcon.setIconLiteral("fas-play");
                bigIcon.setIconColor(javafx.scene.paint.Color.WHITE);
            } else {
                if (vlcPlayer.status().state() == uk.co.caprica.vlcj.player.base.State.STOPPED ||
                        vlcPlayer.status().state() == uk.co.caprica.vlcj.player.base.State.ENDED) {
                    try {
                        playTrack(
                                albumHeading,
                                titleLabel,
                                progressSlider,
                                leftTime,
                                rightTime,
                                controlsWrapper,
                                bottomBar,
                                downloadLabel,
                                true);
                    } catch (Exception ex) {
                        ex.printStackTrace();
                    }
                } else {
                    vlcPlayer.controls().play();
                    userPaused = false;
                    bigIcon.setIconLiteral("fas-pause");
                    bigIcon.setIconColor(javafx.scene.paint.Color.WHITE);
                }
            }
        };

        bigPlayBtn.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, clickHandler);
        playContainer.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, clickHandler);
    }

    private void stopPlayback(Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            Label downloadLabel) {

        // Intentionally NOT removing VLC listener or setting vlcHandlersAttached to
        // false
        // to prevent JNA native callback memory leaks

        if (crossfadeEngine != null) {
            crossfadeEngine.cancelCrossfade();
        }
        cleanupTempFile();

        if (vlcPlayer != null) {
            try {
                vlcPlayer.controls().stop();
            } catch (Exception ignored) {
            }
        }

        if (leftTime != null) {
            try {
                leftTime.textProperty().unbind();
            } catch (Exception ignored) {
            }
        }

        if (rightTime != null) {
            try {
                rightTime.textProperty().unbind();
            } catch (Exception ignored) {
            }
        }

        if (downloadLabel != null) {
            try {
                downloadLabel.textProperty().unbind();
            } catch (Exception ignored) {
            }
        }

        if (progressSlider != null) {
            try {
                progressSlider.valueProperty().unbind();
            } catch (Exception ignored) {
            }
            progressSlider.setValue(0);
        }

        if (leftTime != null) {
            leftTime.setText("0:00");
        }

        if (rightTime != null) {
            rightTime.setText("-0:00");
        }

        if (downloadLabel != null) {
            downloadLabel.textProperty().bind(Bindings.concat(
                    "0% ",
                    LanguageManager.createStringBinding("label.download")));
        }

        if (downloadManager != null) {
            downloadManager.stop();
            downloadManager = null;
        }

        FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);
        if (bigIcon != null) {
            bigIcon.setIconLiteral("fas-play");
            bigIcon.setIconColor(javafx.scene.paint.Color.WHITE);
        }
    }

    private String encodeMediaUrl(String rawUrl) {
        try {
            URL url = new URL(rawUrl);
            String normalizedPath = Normalizer.normalize(url.getPath(), Normalizer.Form.NFC);

            String encodedPath = Arrays.stream(normalizedPath.split("/"))
                    .map(segment -> URLEncoder.encode(segment, StandardCharsets.UTF_8)
                            .replace("+", "%20"))
                    .collect(Collectors.joining("/"));

            String protocol = url.getProtocol();
            String host = url.getHost();
            int port = url.getPort();
            String portStr = (port == -1) ? "" : ":" + port;

            return protocol + "://" + host + portStr + encodedPath;

        } catch (Exception e) {
            System.err.println("URL Encoding Error: " + e.getMessage());
            return rawUrl;
        }
    }

    private File decryptToTemp(File encryptedFile) throws Exception {
        File tempDir = new File(System.getProperty("user.home")
                + File.separator + ".scamusica"
                + File.separator + "temp");
        tempDir.mkdirs();
        File tempFile = new File(tempDir, "play_" + System.currentTimeMillis() + ".mp3");

        try (FileInputStream fis = new FileInputStream(encryptedFile);
                CipherInputStream cis = CryptoUtil.decrypt(fis);
                FileOutputStream fos = new FileOutputStream(tempFile)) {

            byte[] buffer = new byte[65536];
            int read;

            while ((read = cis.read(buffer)) != -1) {
                fos.write(buffer, 0, read);
            }
        }

        return tempFile;
    }

    private void cleanupTempFile() {
        synchronized (this) {
            if (crossfadeEngine != null && crossfadeEngine.isCrossfading()) {
                return;
            }
            if (currentTempFile != null) {
                try {
                    if (currentTempFile.exists()) {
                        currentTempFile.delete();
                        AppLogger.log("[TEMP] Deleted: " + currentTempFile.getName());
                    }
                } catch (Exception e) {
                    AppLogger.log("[TEMP] Failed to delete: " + e.getMessage());
                }
                currentTempFile = null;
            }
        }
    }

    private void migrateFromSequenceFolders() {
        File downloadsDir = new File(System.getProperty("user.home") + File.separator + ".scamusica" + File.separator + "downloads");
        File songsDir = new File(SONGS_DIR);

        if (!songsDir.exists()) {
            songsDir.mkdirs();
        }

        if (downloadsDir.exists() && downloadsDir.isDirectory()) {
            File[] sequenceFolders = downloadsDir.listFiles(File::isDirectory);
            if (sequenceFolders != null) {
                AppLogger.log("[MIGRATE] Found legacy sequence folders. Starting migration to unified songs folder.");
                for (File seqDir : sequenceFolders) {
                    File[] datFiles = seqDir.listFiles((dir, name) -> name.endsWith(".dat"));
                    if (datFiles != null) {
                        for (File datFile : datFiles) {
                            File targetFile = new File(songsDir, datFile.getName());
                            if (!targetFile.exists()) {
                                if (datFile.renameTo(targetFile)) {
                                    AppLogger.log("[MIGRATE] Moved: " + datFile.getName());
                                } else {
                                    AppLogger.log("[MIGRATE] Failed to move: " + datFile.getAbsolutePath());
                                }
                            } else {
                                datFile.delete();
                            }
                        }
                    }
                    seqDir.delete();
                }
                downloadsDir.delete();
                AppLogger.log("[MIGRATE] Migration complete.");
            }
        }
    }

    private String formatTime(long seconds) {
        long m = seconds / 60;
        long s = seconds % 60;
        return String.format("%d:%02d", m, s);
    }

    public static void main(String[] args) {
        launch(args);
    }

    private int getCurrentAdVolume() {
        return currentAdVolume;
    }

    private void checkAndApplyVolumeSchedule() {
        if (currentVolumeSettings == null) return;
        
        java.time.LocalTime now = java.time.LocalTime.now(java.time.ZoneId.of("UTC"));
        VolumeSchedule activeSchedule = null;

        if (currentVolumeSettings.getSchedules() != null) {
            for (VolumeSchedule schedule : currentVolumeSettings.getSchedules()) {
                try {
                    java.time.LocalTime start = java.time.LocalTime.parse(schedule.getStartTime());
                    java.time.LocalTime end = java.time.LocalTime.parse(schedule.getEndTime());
                    
                    boolean isActive = false;
                    if (start.isBefore(end)) {
                        isActive = !now.isBefore(start) && now.isBefore(end);
                    } else {
                        isActive = !now.isBefore(start) || now.isBefore(end);
                    }
                    
                    if (isActive) {
                        activeSchedule = schedule;
                        break;
                    }
                } catch (Exception ex) {
                    AppLogger.log("[VolumeScheduler] Failed to parse schedule time: " + ex.getMessage());
                }
            }
        }

        if (adPlayer != null && adPlayer.isPlayingAd()) {
            return;
        }

        Integer targetScheduleId = activeSchedule != null ? activeSchedule.getId() : null;

        final boolean isVolumeFromAdmin = currentVolumeSettings.getMusicVolume() != null &&
                currentVolumeSettings.getVolumeSource() != null &&
                ("admin".equalsIgnoreCase(currentVolumeSettings.getVolumeSource()) ||
                 "group".equalsIgnoreCase(currentVolumeSettings.getVolumeSource()) || 
                 "player".equalsIgnoreCase(currentVolumeSettings.getVolumeSource()));
        final boolean isScheduleActive = activeSchedule != null;
        final boolean shouldDisableSlider = isVolumeFromAdmin || isScheduleActive;

        Platform.runLater(() -> {
            try {
                if (globalBottomBar != null && controlsUtil != null) {
                    Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                    if (volumeSlider != null) {
                        volumeSlider.setDisable(shouldDisableSlider);
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });

        int defaultVol = (int) DEFAULT_SAFE_VOLUME;
        int rawMusicVol = activeSchedule != null && activeSchedule.getMusicVolume() != null
                ? activeSchedule.getMusicVolume()
                : (currentVolumeSettings.getMusicVolume() != null ? currentVolumeSettings.getMusicVolume() : defaultVol);
        int rawAdVol = activeSchedule != null && activeSchedule.getAdVolume() != null
                ? activeSchedule.getAdVolume()
                : (currentVolumeSettings.getAdVolume() != null ? currentVolumeSettings.getAdVolume() : defaultVol);

        final int newMusicVolume = Math.max(0, Math.min(100, rawMusicVol));
        final int newAdVolume = Math.max(0, Math.min(100, rawAdVol));

        currentAdVolume = newAdVolume;

        int currentSetVol = (int) prefs.getDouble(PREF_VOLUME, DEFAULT_SAFE_VOLUME);
        // Also check actual VLC volume — after ad playback VLC may still be at ad volume
        // even though PREF_VOLUME is correct
        int actualVlcVol = -1;
        try {
            if (vlcPlayer != null && vlcPlayer.audio() != null) {
                actualVlcVol = vlcPlayer.audio().volume();
            }
        } catch (Exception ignored) {}
        int expectedVlcVol = toSafeVlcVolume(newMusicVolume);
        boolean vlcVolumeDrifted = (actualVlcVol >= 0 && Math.abs(actualVlcVol - expectedVlcVol) > 2);
        boolean volumeNeedsUpdate = (newMusicVolume != currentSetVol) || vlcVolumeDrifted;
        boolean scheduleChanged = isFirstVolumeApply || !java.util.Objects.equals(currentScheduleId, targetScheduleId);

        if (scheduleChanged || (shouldDisableSlider && volumeNeedsUpdate)) {
            currentScheduleId = targetScheduleId;
            isFirstVolumeApply = false;

            AppLogger.log("[VolumeScheduler] Applying new volume settings: Music=" + newMusicVolume + ", Ad="
                    + newAdVolume);

            Platform.runLater(() -> {
                try {
                    prefs.putDouble(PREF_VOLUME, newMusicVolume);
                    if (crossfadeEngine != null) {
                        crossfadeEngine.setTargetVolume(newMusicVolume);
                    } else if (vlcPlayer != null && vlcPlayer.audio() != null) {
                        vlcPlayer.audio().setVolume(toSafeVlcVolume(newMusicVolume));
                    }
                    if (globalBottomBar != null && controlsUtil != null) {
                        Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                        if (volumeSlider != null) {
                            volumeSlider.setValue(newMusicVolume);
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
        }
    }

    /**
     * Deletes download folders and cache files for sequences that are
     * no longer assigned to this player (unassigned, deleted, or expired).
     */
    private void cleanupOrphanedSequences(List<String> serverTitles) {
        try {
            Set<Integer> defaultSongIds = apiService.fetchDefaultSequenceSongIds();
            if (defaultSongIds == null || defaultSongIds.isEmpty()) {
                AppLogger.log("[CLEANUP] Safety abort: Default sequence API returned empty/failed.");
                return;
            }

            File dir = new File(SONGS_DIR);
            if (!dir.exists() || !dir.isDirectory()) return;

            File[] files = dir.listFiles();
            if (files == null) return;

            int deletedCount = 0;
            for (File f : files) {
                if (!f.isDirectory() && f.getName().startsWith("song-") && f.getName().endsWith(".dat")) {
                    try {
                        int songId = Integer.parseInt(f.getName().substring(5, f.getName().length() - 4));
                        if (!defaultSongIds.contains(songId)) {
                            if (f.delete()) {
                                deletedCount++;
                            }
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
            if (deletedCount > 0) {
                AppLogger.log("[CLEANUP] Removed " + deletedCount + " orphaned song files not present in the default sequence.");
            }
        } catch (Exception e) {
            AppLogger.log("[CLEANUP] Error during orphaned sequence cleanup: " + e.getMessage());
        }
    }

    private void shutdownApp() {
        AppLogger.log("[APP] Closing application");
        AppLogger.close();

        running = false;

        try {
            WebSocketListener.getInstance().stop();
        } catch (Exception ignored) {}

        if (queueWorkerThread != null) {
            queueWorkerThread.interrupt();
        }

        if (schedular != null) {
            schedular.shutdownNow();
        }

        if (crossfadeEngine != null) {
            try {
                crossfadeEngine.release();
            } catch (Exception ignored) {
            }
        } else if (vlcPlayer != null) {
            try {
                vlcPlayer.controls().stop();
            } catch (Exception ignored) {
            }
        }

        if (startupDelayer != null) {
            startupDelayer.shutdownNow();
        }

        if (asyncExecutor != null) {
            asyncExecutor.shutdownNow();
        }

        if (downloadManager != null) {
            try {
                downloadManager.stop();
            } catch (Exception ignored) {
            }
        }

        if (adScheduler != null) {
            adScheduler.stop();
        }
        if (adPlayer != null) {
            adPlayer.stop();
        }
        
        AdDownloadManager.shutdown();

        NetworkMonitor.getInstance().stop();
        MemoryWatchdog.getInstance().stop();
        HeartbeatService.getInstance().stop();
        LogSyncService.getInstance().stop();

        if (ledVuMeter != null) {
            ledVuMeter.stop();
        }
        if (audioCallbackHandler != null) {
            audioCallbackHandler.close();
        }
    }

    private void setupCrossfadeListener() {
        if (crossfadeEngine == null) return;
        crossfadeEngine.setListener(new CrossfadeEngine.CrossfadeListener() {
            @Override
            public void onCrossfadeStarted(PlaylistTrack incomingTrack, File incomingTempFile) {
                AppLogger.log("[CROSSFADE] Transition started into: " + (incomingTrack != null ? incomingTrack.getTitle() : ""));
                try {
                    synchronized (playQueue) {
                        if (!playQueue.isEmpty()) {
                            currentTrackIndex = (currentTrackIndex + 1) % playQueue.size();
                        }
                    }

                    if (incomingTrack != null) {
                        PlaybackHistoryLogger.logSong(incomingTrack);

                        String folderTitle = incomingTrack.getFolderTitle();
                        if (folderTitle != null && !folderTitle.trim().isEmpty()) {
                            globalAlbumHeading.textProperty().unbind();
                            globalAlbumHeading.setText(folderTitle);
                        } else {
                            globalAlbumHeading.textProperty().bind(LanguageManager.createStringBinding("label.unknownFolder"));
                        }

                        globalTitleLabel.setText(incomingTrack.getTitle());

                        if (albumImageView != null) {
                            String albumImgUrl = incomingTrack.getAlbumImageUrl();
                            if (albumImgUrl != null && !albumImgUrl.trim().isEmpty()) {
                                if (!albumImgUrl.equals(currentAlbumImgUrl)) {
                                    currentAlbumImgUrl = albumImgUrl;
                                    albumImageView.setImage(defaultAlbumImage);
                                    asyncExecutor.submit(() -> {
                                        try {
                                            Image image = com.musicplayer.scamusica.util.ImageCache.getImage(albumImgUrl);
                                            Platform.runLater(() -> {
                                                if (image != null) {
                                                    albumImageView.setImage(image);
                                                }
                                            });
                                        } catch (Exception ex) {
                                            ex.printStackTrace();
                                        }
                                    });
                                }
                            } else {
                                currentAlbumImgUrl = null;
                                albumImageView.setImage(defaultAlbumImage);
                            }
                        }
                    }
                } catch (Exception ex) {
                    AppLogger.log("[CROSSFADE] Error updating UI on crossfade start: " + ex.getMessage());
                }
            }

            @Override
            public void onCrossfadeCompleted(MediaPlayer newActivePlayer, PlaylistTrack currentTrack, File outgoingTempFile) {
                AppLogger.log("[CROSSFADE] Transition completed into active player: " + (currentTrack != null ? currentTrack.getTitle() : ""));
                if (globalProgressSlider != null) globalProgressSlider.setValue(0);
                if (globalLeftTime != null) globalLeftTime.setText("00:00");
                if (globalRightTime != null) globalRightTime.setText("-00:00");
                vlcPlayer = newActivePlayer;
                vlcPlayerComponent = crossfadeEngine.getActiveComponent();
                if (adPlayer != null) {
                    adPlayer.setMediaPlayer(vlcPlayer);
                }
                if (ledVuMeter != null) {
                    ledVuMeter.start();
                }

                if (outgoingTempFile != null && outgoingTempFile.exists()) {
                    try {
                        outgoingTempFile.delete();
                        AppLogger.log("[CROSSFADE] Deleted outgoing temp file: " + outgoingTempFile.getName());
                    } catch (Exception e) {
                        AppLogger.log("[CROSSFADE] Failed to delete outgoing temp file: " + e.getMessage());
                    }
                }

                prepareNextTrackForCrossfade();
            }

            @Override
            public void onCrossfadeFailed(Exception e) {
                AppLogger.log("[CROSSFADE] Transition failed: " + e.getMessage());
            }
        });
    }

    private void prepareNextTrackForCrossfade() {
        if (crossfadeEngine == null || !crossfadeEngine.isCrossfadeEnabled()) {
            return;
        }

        asyncExecutor.submit(() -> {
            try {
                // Short stabilization delay to let currentTrackIndex settle
                Thread.sleep(500);

                PlaylistTrack nextTrack = null;
                synchronized (playQueue) {
                    if (playQueue.isEmpty()) {
                        return;
                    }
                    int nextIndex = (currentTrackIndex + 1) % playQueue.size();
                    nextTrack = playQueue.get(nextIndex);
                }

                if (nextTrack == null) {
                    return;
                }

                File encryptedFile = new File(SONGS_DIR, "song-" + nextTrack.getId() + ".dat");
                String mediaPath = null;
                File tempFile = null;

                if (encryptedFile.exists() && encryptedFile.length() > 10_000) {
                    try {
                        tempFile = decryptToTemp(encryptedFile);
                        mediaPath = tempFile.getAbsolutePath();
                    } catch (Exception ex) {
                        AppLogger.log("[CROSSFADE] Failed to decrypt next track: " + ex.getMessage());
                    }
                }

                if (mediaPath == null) {
                    if (nextTrack.getUrl() != null && !nextTrack.getUrl().trim().isEmpty()) {
                        String safeUrl = encodeMediaUrl(nextTrack.getUrl());
                        if (!safeUrl.contains(".mp3")) {
                            safeUrl += "?ext=.mp3";
                        }
                        mediaPath = safeUrl;
                    }
                }

                if (mediaPath != null) {
                    crossfadeEngine.prepareNextTrack(nextTrack, mediaPath, tempFile);
                }
            } catch (Exception e) {
                AppLogger.log("[CROSSFADE] Error preparing next track: " + e.getMessage());
            }
        });
    }
}