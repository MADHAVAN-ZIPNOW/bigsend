import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.*;
import javax.imageio.stream.FileImageOutputStream;

/** One-off: writes the baseline and progressive JPEG samples used by the tests and the in-app self-test.
 *  Run:  D:\jdk17\bin\java tools\GenJpegs.java <outDir> */
public class GenJpegs {
    public static void main(String[] a) throws Exception {
        File dir = new File(a[0]); dir.mkdirs();
        int w = 640, h = 480;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        java.util.Random r = new java.util.Random(11);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int n = r.nextInt(24);
            int R = Math.min(255, x * 255 / w + n), G = Math.min(255, y * 255 / h + n), B = ((x ^ y) & 0xFF);
            if (((x / 40) + (y / 40)) % 2 == 0) { R = 255 - R; }
            img.setRGB(x, y, (R << 16) | (G << 8) | B);
        }
        for (boolean prog : new boolean[]{false, true}) {
            ImageWriter wr = ImageIO.getImageWritersByFormatName("jpeg").next();
            ImageWriteParam p = wr.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT); p.setCompressionQuality(0.88f);
            p.setProgressiveMode(prog ? ImageWriteParam.MODE_DEFAULT : ImageWriteParam.MODE_DISABLED);
            File f = new File(dir, prog ? "progressive.jpg" : "baseline.jpg");
            try (FileImageOutputStream o = new FileImageOutputStream(f)) { wr.setOutput(o); wr.write(null, new IIOImage(img, null, null), p); }
            wr.dispose();
            System.out.println(f + " " + f.length());
        }
    }
}
