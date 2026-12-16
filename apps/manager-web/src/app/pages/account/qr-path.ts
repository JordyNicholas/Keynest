import qrcode from 'qrcode-generator';

// Only the Account page draws QR codes, so the library stays in its lazy chunk.
/**
 * The QR code of an `otpauth://` URI as one SVG path, drawn in the page (no image request, no HTML injection). The
 * path uses one unit per module inside a four-module quiet zone; `size` is the viewBox width and height.
 */
export function qrPath(uri: string): { size: number; path: string } {
  const code = qrcode(0, 'M');
  code.addData(uri, 'Byte');
  code.make();
  const count = code.getModuleCount();
  const quiet = 4;
  const parts: string[] = [];
  for (let row = 0; row < count; row++)
    for (let col = 0; col < count; col++)
      if (code.isDark(row, col)) parts.push(`M${col + quiet} ${row + quiet}h1v1h-1z`);
  return { size: count + 2 * quiet, path: parts.join('') };
}
