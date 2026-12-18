package com.backend.desktop;

import com.backend.lan.LanDiscoveryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Desktop Native Launcher: System Tray Icon and Chromeless App Window Launcher.
 * Activates when Teilen runs in desktop mode with an active display.
 */
@Component
public class DesktopLauncher implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(DesktopLauncher.class);

    @Value("${teilen.mode:cloud}")
    private String mode;

    @Value("${server.port:45890}")
    private int port;

    @Autowired
    private Environment environment;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired(required = false)
    private LanDiscoveryService lanDiscoveryService;

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!isDesktopMode()) {
            return;
        }

        log.info("Teilen Desktop mode active. Initializing desktop integration...");

        // Launch app window and system tray in background thread to avoid blocking startup
        Thread desktopThread = new Thread(() -> {
            initSystemTray();
            launchAppWindow();
        }, "teilen-desktop-launcher");
        desktopThread.setDaemon(true);
        desktopThread.start();
    }

    private boolean isDesktopMode() {
        return "desktop".equalsIgnoreCase(mode) || environment.matchesProfiles("desktop");
    }

    private void initSystemTray() {
        if (GraphicsEnvironment.isHeadless()) {
            log.info("Headless environment detected; skipping SystemTray initialization.");
            return;
        }

        if (!SystemTray.isSupported()) {
            log.info("SystemTray is not supported on this platform.");
            return;
        }

        try {
            SystemTray tray = SystemTray.getSystemTray();
            Image iconImage = loadOrGenerateTrayIcon();

            PopupMenu popup = new PopupMenu();

            MenuItem itemOpen = new MenuItem("Open Teilen Vault");
            itemOpen.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
            itemOpen.addActionListener(e -> launchAppWindow());
            popup.add(itemOpen);

            String localIp = getPrimaryIp();
            MenuItem itemStatus = new MenuItem("LAN Status: Online (" + localIp + ":" + port + ")");
            itemStatus.setEnabled(false);
            popup.add(itemStatus);

            MenuItem itemFolder = new MenuItem("Open Received Files Folder");
            itemFolder.addActionListener(e -> openReceivedFilesFolder());
            popup.add(itemFolder);

            popup.addSeparator();

            MenuItem itemQuit = new MenuItem("Quit Teilen Desktop");
            itemQuit.addActionListener(e -> quitApplication());
            popup.add(itemQuit);

            TrayIcon trayIcon = new TrayIcon(iconImage, "Teilen Desktop (Port " + port + ")", popup);
            trayIcon.setImageAutoSize(true);
            trayIcon.addActionListener(e -> launchAppWindow());

            tray.add(trayIcon);
            log.info("Native System Tray icon initialized successfully.");
        } catch (Exception e) {
            log.warn("Could not initialize System Tray: {}", e.getMessage());
        }
    }

    private Image loadOrGenerateTrayIcon() {
        try (InputStream is = getClass().getResourceAsStream("/static/favicon.png")) {
            if (is != null) {
                BufferedImage img = ImageIO.read(is);
                if (img != null) return img;
            }
        } catch (Exception ignored) {
        }

        // Programmatic clean crisp cyan icon
        int size = 32;
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(15, 23, 42)); // dark slate circle
        g.fillRoundRect(0, 0, size, size, 8, 8);
        g.setColor(new Color(56, 189, 248)); // sky blue
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 18));
        g.drawString("T", 8, 23);
        g.dispose();
        return img;
    }

    private void launchAppWindow() {
        String appUrl = "http://127.0.0.1:" + port;
        String os = System.getProperty("os.name", "").toLowerCase();

        boolean chromelessLaunched = false;

        // Try chromeless app mode
        if (os.contains("linux")) {
            String[] browsers = {"google-chrome", "chromium", "chromium-browser", "brave-browser", "microsoft-edge"};
            for (String b : browsers) {
                if (isExecutableInPath(b)) {
                    try {
                        new ProcessBuilder(b, "--app=" + appUrl).start();
                        log.info("Launched chromeless app window using {}", b);
                        chromelessLaunched = true;
                        break;
                    } catch (Exception ignored) {
                    }
                }
            }
        } else if (os.contains("win")) {
            try {
                new ProcessBuilder("cmd.exe", "/c", "start", "msedge", "--app=" + appUrl).start();
                chromelessLaunched = true;
            } catch (Exception ignored) {
            }
        } else if (os.contains("mac")) {
            try {
                new ProcessBuilder("open", "-a", "Google Chrome", "--args", "--app=" + appUrl).start();
                chromelessLaunched = true;
            } catch (Exception ignored) {
            }
        }

        // Fallback to default browser
        if (!chromelessLaunched) {
            try {
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    Desktop.getDesktop().browse(URI.create(appUrl));
                    log.info("Opened default browser via Desktop.browse: {}", appUrl);
                } else if (os.contains("linux")) {
                    new ProcessBuilder("xdg-open", appUrl).start();
                } else if (os.contains("win")) {
                    new ProcessBuilder("cmd.exe", "/c", "start", appUrl).start();
                } else if (os.contains("mac")) {
                    new ProcessBuilder("open", appUrl).start();
                }
            } catch (Exception e) {
                log.warn("Could not automatically launch browser/window: {}", e.getMessage());
            }
        }
    }

    private void openReceivedFilesFolder() {
        Path blobDir = resolveBlobDir();
        try {
            Files.createDirectories(blobDir);
            String os = System.getProperty("os.name", "").toLowerCase();
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(blobDir.toFile());
            } else if (os.contains("linux")) {
                new ProcessBuilder("xdg-open", blobDir.toString()).start();
            } else if (os.contains("win")) {
                new ProcessBuilder("explorer.exe", blobDir.toString()).start();
            } else if (os.contains("mac")) {
                new ProcessBuilder("open", blobDir.toString()).start();
            }
        } catch (Exception e) {
            log.warn("Could not open files folder {}: {}", blobDir, e.getMessage());
        }
    }

    private void quitApplication() {
        log.info("Quitting Teilen Desktop...");
        try {
            int exitCode = SpringApplication.exit(applicationContext, () -> 0);
            System.exit(exitCode);
        } catch (Exception e) {
            System.exit(0);
        }
    }

    private Path resolveBlobDir() {
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".teilen", "ephemeral_blobs");
    }

    private String getPrimaryIp() {
        if (lanDiscoveryService != null) {
            List<String> ips = lanDiscoveryService.getLocalIps();
            if (!ips.isEmpty()) {
                return ips.get(0);
            }
        }
        return "127.0.0.1";
    }

    private boolean isExecutableInPath(String executable) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return false;
        String[] paths = pathEnv.split(File.pathSeparator);
        for (String p : paths) {
            File f = new File(p, executable);
            if (f.isFile() && f.canExecute()) {
                return true;
            }
        }
        return false;
    }
}
