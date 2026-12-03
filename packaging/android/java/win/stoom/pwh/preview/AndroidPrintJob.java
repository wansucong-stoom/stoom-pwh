package win.stoom.pwh.preview;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.pdf.PdfDocument;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.pdf.PrintedPdfDocument;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class AndroidPrintJob extends PrintDocumentAdapter {
    private final MainActivity activity;
    private final String name;
    private final List<File> pages;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private PrintAttributes attributes;

    AndroidPrintJob(MainActivity activity, String name, List<File> pages) {
        this.activity = activity;
        this.name = name;
        this.pages = new ArrayList<>(pages);
    }

    @Override public void onLayout(PrintAttributes oldAttributes, PrintAttributes newAttributes,
                                    CancellationSignal signal, LayoutResultCallback callback, Bundle extras) {
        if (signal.isCanceled()) {
            callback.onLayoutCancelled();
            return;
        }
        attributes = newAttributes;
        PrintDocumentInfo info = new PrintDocumentInfo.Builder(name)
            .setPageCount(pages.size()).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build();
        callback.onLayoutFinished(info, !newAttributes.equals(oldAttributes));
    }

    @Override public void onWrite(PageRange[] ranges, ParcelFileDescriptor destination,
                                  CancellationSignal signal, WriteResultCallback callback) {
        PrintAttributes settings = attributes;
        worker.execute(() -> {
            List<PageRange> written = new ArrayList<>();
            try (OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(destination)) {
                PrintedPdfDocument pdf = new PrintedPdfDocument(activity, settings);
                try {
                    for (int index = 0; index < pages.size() && !signal.isCanceled(); index++) {
                        if (!requested(ranges, index)) continue;
                        writePage(pdf, index);
                        written.add(new PageRange(index, index));
                    }
                    if (!signal.isCanceled()) pdf.writeTo(output);
                } finally {
                    pdf.close();
                }
            } catch (IOException | RuntimeException error) {
                activity.runOnUiThread(() -> {
                    if (signal.isCanceled()) callback.onWriteCancelled();
                    else callback.onWriteFailed("인쇄용 문서를 만들지 못했습니다.");
                });
                return;
            }
            PageRange[] completed = written.toArray(new PageRange[0]);
            activity.runOnUiThread(() -> {
                if (signal.isCanceled()) callback.onWriteCancelled();
                else callback.onWriteFinished(completed);
            });
        });
    }

    private void writePage(PrintedPdfDocument pdf, int index) throws IOException {
        Bitmap image = BitmapFactory.decodeFile(pages.get(index).getAbsolutePath());
        if (image == null) throw new IOException("Missing rendered page");
        PdfDocument.Page page = pdf.startPage(index + 1);
        try {
            Rect content = pdf.getPageContentRect();
            float scale = Math.min((float) content.width() / image.getWidth(),
                                   (float) content.height() / image.getHeight());
            float width = image.getWidth() * scale;
            float height = image.getHeight() * scale;
            // The page canvas starts at the printable area's origin.
            float left = (content.width() - width) / 2;
            float top = (content.height() - height) / 2;
            page.getCanvas().drawBitmap(image, null, new RectF(left, top, left + width, top + height),
                                        new Paint(Paint.FILTER_BITMAP_FLAG));
        } finally {
            pdf.finishPage(page);
            image.recycle();
        }
    }

    private static boolean requested(PageRange[] ranges, int index) {
        for (PageRange range : ranges) {
            if (index >= range.getStart() && index <= range.getEnd()) return true;
        }
        return false;
    }

    @Override public void onFinish() {
        if (worker.isShutdown()) return;
        worker.execute(() -> {
            for (File page : pages) page.delete();
        });
        worker.shutdown();
    }
}
