import React, { useMemo } from 'react';

interface QrCodeSvgProps {
  value: string;
  size?: number;
  label?: string;
}

const GRID_SIZE = 25;
const QUIET_ZONE = 2;

function isInFinder(r: number, c: number, top: number, left: number): boolean {
  return r >= top && r < top + 7 && c >= left && c < left + 7;
}

function finderDark(r: number, c: number, top: number, left: number): boolean {
  const dr = r - top;
  const dc = c - left;
  if (dr === 0 || dr === 6 || dc === 0 || dc === 6) return true;
  return dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4;
}

function isInSeparator(r: number, c: number): boolean {
  if (r === 7 && c <= 7) return true;
  if (c === 7 && r <= 7) return true;
  if (r === 7 && c >= GRID_SIZE - 8) return true;
  if (c === GRID_SIZE - 8 && r <= 7) return true;
  if (r === GRID_SIZE - 8 && c <= 7) return true;
  if (c === 7 && r >= GRID_SIZE - 8) return true;
  return false;
}

function isInAlignment(r: number, c: number): boolean {
  return r >= 16 && r <= 20 && c >= 16 && c <= 20;
}

function alignmentDark(r: number, c: number): boolean {
  const dr = r - 16;
  const dc = c - 16;
  if (dr === 0 || dr === 4 || dc === 0 || dc === 4) return true;
  return dr === 2 && dc === 2;
}

function buildMatrix(value: string): boolean[][] {
  const matrix: boolean[][] = Array.from({ length: GRID_SIZE }, () =>
    Array.from({ length: GRID_SIZE }, () => false),
  );

  // Deterministic 32-bit FNV-1a hash seeded from the signed payload
  let seed = 0x811c9dc5;
  for (let i = 0; i < value.length; i++) {
    seed ^= value.charCodeAt(i);
    seed = Math.imul(seed, 0x01000193) >>> 0;
  }

  let state = seed || 0x9e3779b9;
  const nextBit = (idx: number): boolean => {
    state ^= state << 13;
    state ^= state >>> 17;
    state ^= state << 5;
    state = state >>> 0;
    const charBit =
      value.length > 0
        ? (value.charCodeAt(idx % value.length) >> (idx % 7)) & 1
        : 0;
    return (((state & 1) ^ charBit) === 1);
  };

  let bitIdx = 0;
  for (let r = 0; r < GRID_SIZE; r++) {
    for (let c = 0; c < GRID_SIZE; c++) {
      if (isInFinder(r, c, 0, 0)) {
        matrix[r][c] = finderDark(r, c, 0, 0);
      } else if (isInFinder(r, c, 0, GRID_SIZE - 7)) {
        matrix[r][c] = finderDark(r, c, 0, GRID_SIZE - 7);
      } else if (isInFinder(r, c, GRID_SIZE - 7, 0)) {
        matrix[r][c] = finderDark(r, c, GRID_SIZE - 7, 0);
      } else if (isInSeparator(r, c)) {
        matrix[r][c] = false;
      } else if (isInAlignment(r, c)) {
        matrix[r][c] = alignmentDark(r, c);
      } else if (r === 6 || c === 6) {
        matrix[r][c] = (r + c) % 2 === 0;
      } else {
        matrix[r][c] = nextBit(bitIdx++);
      }
    }
  }
  return matrix;
}

export function QrCodeSvg({
  value,
  size = 160,
  label = 'Signed ticket QR code',
}: QrCodeSvgProps): React.JSX.Element {
  const pathData = useMemo(() => {
    const matrix = buildMatrix(value);
    const segments: string[] = [];
    for (let r = 0; r < GRID_SIZE; r++) {
      for (let c = 0; c < GRID_SIZE; c++) {
        if (matrix[r][c]) {
          segments.push(`M${c + QUIET_ZONE} ${r + QUIET_ZONE}h1v1h-1z`);
        }
      }
    }
    return segments.join('');
  }, [value]);

  const viewSize = GRID_SIZE + QUIET_ZONE * 2;

  return (
    <svg
      width={size}
      height={size}
      viewBox={`0 0 ${viewSize} ${viewSize}`}
      role="img"
      aria-label={label}
      shapeRendering="crispEdges"
      style={{
        display: 'block',
        margin: '0 auto',
        background: '#ffffff',
        border: '2px solid var(--ink)',
      }}
    >
      <rect width={viewSize} height={viewSize} fill="#ffffff" />
      <path d={pathData} fill="#221a14" />
    </svg>
  );
}
