import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.*;

/** Raster packaging for the supplied 1254px artwork. Run from the project root. */
class BuildIcons {
    static final int NAVY = 0x001a40;
    static final String RES = "app/src/main/res/";
    static BufferedImage square(int n) {
        return new BufferedImage(n, n, BufferedImage.TYPE_INT_ARGB);
    }
    static void save(BufferedImage im, String path) throws IOException {
        File out = new File(path + ".png");
        out.getParentFile().mkdirs();
        ImageIO.write(im, "png", out);
    }
    static BufferedImage scale(BufferedImage src, int n) {
        if (src.getWidth() > 2*n) src = scale(src, n*2);
        BufferedImage out = square(n);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(src, 0, 0, n, n, null);
        g.dispose();
        return out;
    }
    static BufferedImage mask(BufferedImage img, int arc) {
        // Simulate a 72dp launcher viewport on the 108dp adaptive layers.
        BufferedImage out = square(864);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(NAVY));
        g.fill(new RoundRectangle2D.Double(0, 0, 864, 864, arc, arc));
        g.setComposite(AlphaComposite.SrcAtop);
        g.drawImage(img, -216, -216, null);
        g.dispose();
        return out;
    }
    public static void main(String[] args) throws IOException {
        BufferedImage src = ImageIO.read(new File("branding/videoanalyzer-original.png"));
        if (src.getWidth()!=1254 || src.getHeight()!=1254) throw new IOException("Unexpected master size");
        int size = 1134;
        BufferedImage logo = square(size), layer = square(1296), mono = square(1296);
        BufferedImage glyph = square(size);
        for (int y=0; y<size; ++y) {
            int left=0, right=size-1;
            // Trim only the outer white matte on each scanline. Preserve white details inside.
            while (left<size && (src.getRGB(left+60,y+68)>>16 & 255)>55) left++;
            while (right>=left && (src.getRGB(right+60,y+68)>>16 & 255)>55) right--;
            for (int x=left; x<=right; ++x) {
                int rgb=src.getRGB(x+60,y+68);
                logo.setRGB(x,y,rgb);
                int distance=Math.min(Math.min(x-left,right-x), Math.min(y-6,size-8-y));
                int opacity=Math.min(255, Math.max(0, distance*4));
                // Keep dark corners continuous with the full-bleed background under other masks.
                layer.setRGB(81+x,81+y, (rgb & 0xffffff) | opacity<<24);
                int alpha=Math.max(0, Math.min(255, ((rgb>>8 & 255)-75)*6));
                // Drop the two ornamental corner glints from the small single-colour silhouette.
                if ((x<650 && y<260) || (x>685 && y>915) || y>960) alpha=0;
                int white=0xffffff | Math.min(opacity,alpha)<<24;
                mono.setRGB(81+x,81+y,white);
                glyph.setRGB(x,y,white);
            }
        }
        save(logo,"branding/videoanalyzer");
        // 1134/1296 of the 72dp viewport = 63dp, inside the 66dp safe diameter for the mark.
        BufferedImage foreground = square(1296), white = square(1296);
        for (BufferedImage dest : new BufferedImage[]{foreground,white}) {
            Graphics2D g = dest.createGraphics();
            g.drawImage(scale(dest==white ? mono : layer,864),216,216,null);
            g.dispose();
        }
        BufferedImage circle = mask(foreground,864);
        int d=0;
        for (String density : new String[]{"mdpi","hdpi","xhdpi","xxhdpi","xxxhdpi"}) {
            int n = new int[]{48,72,96,144,192}[d++];
            String mip=RES+"mipmap-"+density+"/ic_launcher";
            String art=RES+"drawable-"+density+"/ic_";
            save(scale(logo,n),mip);
            save(scale(circle,n),mip+"_round");
            save(scale(foreground,n*9/4),art+"launcher_foreground");
            save(scale(white,n*9/4),art+"launcher_mono");
            save(scale(glyph,n/2),art+"relay_notification");
        }
        BufferedImage sheet = new BufferedImage(1000,200,BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        g.setColor(new Color(0xeaeef4));
        g.fillRect(0,0,1000,200);
        int x=12;
        for (BufferedImage im : new BufferedImage[]{logo,circle,mask(foreground,380),mask(white,864)}) {
            g.drawImage(scale(im,176),x,12,null);
            x+=200;
        }
        g.setColor(new Color(0x263445));
        g.fillRoundRect(812,12,176,176,48,48);
        for(int n:new int[]{24,48}) g.drawImage(scale(glyph,n),900-n/2, n==24 ? 48 : 100,null);
        g.dispose();
        save(sheet,"branding/icon-masks");
    }
}
