package online.kbpf.dg_lab.client.createQR;

import java.awt.Desktop;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import online.kbpf.dg_lab.client.Dg_labClient;
import online.kbpf.dg_lab.client.Config.ModConfig;
import online.kbpf.dg_lab.protocol.DgLabV4Protocol;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.mojang.logging.LogUtils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import org.slf4j.Logger;

import javax.imageio.ImageIO;


public class ToolQR {
    private static final Logger LOGGER = LogUtils.getLogger();

    private ToolQR() {
    }

    public static void CreateQR() {
        showStatus("正在连接 DG-LAB 官方中继…", 0xFFFF55);
        Thread.startVirtualThread(() -> {
            try {
                String url = Dg_labClient.webSocketServer.awaitRelayPairingUrl(8_000L);
                boolean officialRelay = !url.isBlank();
                if (url.isBlank()) {
                    ModConfig config = Dg_labClient.modConfig;
                    String address = config.getAddress();
                    if ("error".equals(address)) {
                        showStatus("官方中继超时，且未找到可用的局域网地址", 0xFF5555);
                        return;
                    }
                    url = DgLabV4Protocol.pairingQrUrl(
                            address,
                            config.getPort(),
                            Dg_labClient.webSocketServer.getLocalControllerId()
                    );
                    showStatus("官方中继超时，已改用局域网直连二维码", 0xFFFF55);
                }

                Map<EncodeHintType, Object> hints = new HashMap<>();
                hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.H);
                hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");

                BitMatrix bitMatrix = new MultiFormatWriter().encode(url, BarcodeFormat.QR_CODE, 300, 300, hints);
                BufferedImage image = new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB);
                for (int x = 0; x < 300; x++) {
                    for (int y = 0; y < 300; y++) {
                        image.setRGB(x, y, bitMatrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
                    }
                }

                File qrCodeFile = new File("QR.png");
                ImageIO.write(image, "png", qrCodeFile);
                LOGGER.info("Created DG-LAB 4 {} pairing QR",
                        officialRelay ? "official-relay" : "local-network");
                showStatus(
                        officialRelay
                                ? "DG-LAB 4 二维码已生成（官方中继）"
                                : "DG-LAB 4 二维码已生成（局域网直连）",
                        0x55FF55
                );
                openFile(qrCodeFile);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                showStatus("DG-LAB 二维码生成已取消", 0xFF5555);
            } catch (Exception exception) {
                LOGGER.error("Failed to create or open the DG-LAB QR code", exception);
                showStatus("DG-LAB 二维码生成失败，请查看日志", 0xFF5555);
            }
        });
    }

    private static void showStatus(String message, int color) {
        MinecraftClient client = MinecraftClient.getInstance();
        client.execute(() -> {
            if (client.player != null) {
                client.player.sendMessage(Text.literal(message).withColor(color), false);
            }
        });
    }

    private static void openFile(File file) throws IOException {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
            try {
                Desktop.getDesktop().open(file);
                return;
            } catch (IOException | UnsupportedOperationException | SecurityException exception) {
                LOGGER.debug("Desktop API could not open the DG-LAB QR code", exception);
            }
        }

        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        ProcessBuilder opener;
        if (osName.contains("win")) {
            opener = new ProcessBuilder("cmd", "/c", "start", "", file.getAbsolutePath());
        } else if (osName.contains("mac")) {
            opener = new ProcessBuilder("open", file.getAbsolutePath());
        } else {
            opener = new ProcessBuilder("xdg-open", file.getAbsolutePath());
        }
        opener.start();
    }
}
