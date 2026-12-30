import { useId } from 'react';

interface BrandLogoProps {
  size?: number;
  className?: string;
}

const SQUIRCLE_PATH =
  'M 38 0 H 90 C 118 0 128 10 128 38 V 90 C 128 118 118 128 90 128 H 38 C 10 128 0 118 0 90 V 38 C 0 10 10 0 38 0 Z';

export function BrandLogo({ size = 32, className }: BrandLogoProps) {
  const uid = useId().replace(/:/g, '');
  const bgId = `fy1otp-bg-${uid}`;
  const clipId = `fy1otp-clip-${uid}`;

  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      viewBox="0 0 128 128"
      width={size}
      height={size}
      fill="none"
      aria-hidden="true"
      className={className}
      style={{ flexShrink: 0, display: 'block' }}
    >
      <defs>
        <linearGradient id={bgId} x1="64" y1="0" x2="64" y2="128" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#273043" />
          <stop offset="100%" stopColor="#111622" />
        </linearGradient>
        <clipPath id={clipId}>
          <path d={SQUIRCLE_PATH} />
        </clipPath>
      </defs>
      <g clipPath={`url(#${clipId})`}>
        <rect width="128" height="128" fill={`url(#${bgId})`} />
        <path d={SQUIRCLE_PATH} stroke="#FFFFFF" strokeOpacity="0.30" strokeWidth="3.2" />
        <g transform="translate(-15.23 -14.03) scale(1.1959)">
          <path
            d="M 32 45 C 32 39 36.8 34 43 34 H 88 C 93 34 95.8 39.8 92.6 43.7 L 83.2 55 H 43 C 36.8 55 32 50.6 32 45 Z"
            fill="#FFFFFF"
          />
          <path
            d="M 32 72 C 32 66.5 36.5 62 42 62 H 75.5 C 80.3 62 83 67.5 80 71.4 L 68.5 86 C 66.6 88.4 63.7 89.8 60.6 89.8 H 42 C 36.5 89.8 32 85.3 32 79.8 V 72 Z"
            fill="#F1F5F9"
            fillOpacity="0.92"
          />
          <circle cx="88" cy="84" r="12.5" fill="#38BDF8" />
        </g>
      </g>
    </svg>
  );
}
