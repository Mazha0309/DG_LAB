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
        ModConfig modConfig = Dg_labClient.modConfig;
        String ipAddress = modConfig.getAddress();
        if(ipAddress.equals("error")) {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player != null) {
                client.player.sendMessage(Text.literal("没有指定的ip地址").withColor(0xFF5555), false);
            }
        }
        else {
            int port = modConfig.getPort();
            StringBuilder url = new StringBuilder("https://www.dungeon-lab.com/app-download.php#DGLAB-SOCKET#ws://")
                    .append(ipAddress)
                    .append(':')
                    .append(port)
                    .append('/')
                    .append(Dg_labClient.webSocketServer.getControllerId());
            String filePath = "QR.png";
            try {
                Map<EncodeHintType, Object> hints = new HashMap<>();
                hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.H);
                hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");

                BitMatrix bitMatrix = new MultiFormatWriter().encode(url.toString(), BarcodeFormat.QR_CODE, 300, 300, hints);

                BufferedImage image = new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB);
                for (int x = 0; x < 300; x++) {
                    for (int y = 0; y < 300; y++) {
                        image.setRGB(x, y, bitMatrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
                    }
                }

                File qrCodeFile = new File(filePath);
                ImageIO.write(image, "png", qrCodeFile);


                openFile(qrCodeFile);
            } catch (Exception e) {
                LOGGER.error("Failed to create or open the DG-LAB QR code", e);
            }
        }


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
