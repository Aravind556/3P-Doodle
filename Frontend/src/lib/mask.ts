/** SAM2's answer for a photo: one score per cell of a coarse grid over the whole photo, > 0 = subject. */
export interface MaskGrid { data: Float32Array; width: number; height: number }

/** A part of the photo, as fractions (0..1) of its width and height. */
export interface Region { x: number; y: number; width: number; height: number }

export const WHOLE_PHOTO: Region = { x: 0, y: 0, width: 1, height: 1 };

/** Box around the subject plus a margin, or null if nothing is selected. */
export function subjectRegion(mask: MaskGrid, margin = 0.15): Region | null {
    let left = mask.width, top = mask.height, right = -1, bottom = -1;
    for (let y = 0; y < mask.height; y++) {
        for (let x = 0; x < mask.width; x++) {
            if (mask.data[y * mask.width + x] <= 0) continue;
            left = Math.min(left, x); right = Math.max(right, x);
            top = Math.min(top, y); bottom = Math.max(bottom, y);
        }
    }
    if (right < 0) return null;
    const padX = (right + 1 - left) * margin;
    const padY = (bottom + 1 - top) * margin;
    const x0 = Math.max(0, (left - padX) / mask.width);
    const y0 = Math.max(0, (top - padY) / mask.height);
    return {
        x: x0, y: y0,
        width: Math.min(1, (right + 1 + padX) / mask.width) - x0,
        height: Math.min(1, (bottom + 1 + padY) / mask.height) - y0,
    };
}

/**
 * Paints the mask for `region` into a canvas of the given size, `inside` for the subject and
 * `outside` for the rest (RGBA). Scores are interpolated first, so the edge is smooth, not blocky.
 */
export function paintMask(mask: MaskGrid, region: Region, width: number, height: number,
    inside: readonly number[], outside: readonly number[]): HTMLCanvasElement {
    const canvas = document.createElement('canvas');
    canvas.width = width;
    canvas.height = height;
    const ctx = canvas.getContext('2d')!;
    const image = ctx.createImageData(width, height);
    const { data, width: gw, height: gh } = mask;
    for (let y = 0; y < height; y++) {
        const gy = Math.min(gh - 1, Math.max(0, (region.y + ((y + 0.5) / height) * region.height) * gh - 0.5));
        const y0 = Math.floor(gy), y1 = Math.min(gh - 1, y0 + 1), fy = gy - y0;
        for (let x = 0; x < width; x++) {
            const gx = Math.min(gw - 1, Math.max(0, (region.x + ((x + 0.5) / width) * region.width) * gw - 0.5));
            const x0 = Math.floor(gx), x1 = Math.min(gw - 1, x0 + 1), fx = gx - x0;
            const above = data[y0 * gw + x0] * (1 - fx) + data[y0 * gw + x1] * fx;
            const below = data[y1 * gw + x0] * (1 - fx) + data[y1 * gw + x1] * fx;
            image.data.set(above * (1 - fy) + below * fy > 0 ? inside : outside, (y * width + x) * 4);
        }
    }
    ctx.putImageData(image, 0, 0);
    return canvas;
}

export function canvasToBlob(canvas: HTMLCanvasElement, type: string, quality?: number): Promise<Blob> {
    return new Promise((resolve, reject) => {
        canvas.toBlob((blob) => (blob ? resolve(blob) : reject(new Error('Could not encode the image'))), type, quality);
    });
}
