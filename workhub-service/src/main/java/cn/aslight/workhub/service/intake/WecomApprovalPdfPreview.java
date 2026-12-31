package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.intake.WecomApprovalClient.Download;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.Semaphore;

/** 浏览器内置阅读器不可用时，按需渲染已鉴权附件的第一页。只返回图片，不落库或替代原件。 */
final class WecomApprovalPdfPreview {
    private static final int MAX_SIDE = 1440;
    private static final Semaphore RENDER_SLOTS = new Semaphore(2);
    private static final String UNAVAILABLE = "无法预览 PDF 首页，请下载原件查看";

    private WecomApprovalPdfPreview() {
    }

    static Download firstPage(byte[] bytes) {
        if (!"application/pdf".equals(WecomApprovalAttachments.previewType(bytes))) {
            throw new IllegalArgumentException("该附件不是 PDF，请重新预览审批单");
        }
        if (!RENDER_SLOTS.tryAcquire()) {
            throw new IllegalArgumentException("PDF 预览繁忙，请稍后重试或下载原件");
        }
        try (var document = Loader.loadPDF(bytes)) {
            if (document.isEncrypted() || document.getNumberOfPages() == 0) {
                throw new IOException(UNAVAILABLE);
            }
            var box = document.getPage(0).getCropBox();
            float longest = Math.max(box.getWidth(), box.getHeight());
            if (!Float.isFinite(longest) || box.getWidth() < 1 || box.getHeight() < 1) {
                throw new IOException(UNAVAILABLE);
            }
            var renderer = new PDFRenderer(document);
            renderer.setSubsamplingAllowed(true);
            var image = renderer.renderImage(0, Math.min(2f, MAX_SIDE / longest));
            var output = new ByteArrayOutputStream();
            try (var stream = new MemoryCacheImageOutputStream(output)) {
                if (!ImageIO.write(image, "png", stream)) {
                    throw new IOException(UNAVAILABLE);
                }
            } finally {
                image.flush();
            }
            return new Download("首页.png", "image/png", output.toByteArray());
        } catch (IOException | RuntimeException ex) {
            throw new IllegalArgumentException(UNAVAILABLE);
        } finally {
            RENDER_SLOTS.release();
        }
    }
}
