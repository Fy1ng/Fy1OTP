import { useId } from 'react';
import qqMailIcon from '../assets/providers/qqmail.png';

export type ProviderId =
  | 'qq'
  | '163'
  | 'gmail'
  | 'outlook'
  | 'm365_edu'
  | 'icloud'
  | 'aliyun'
  | 'exmail_qq'
  | 'feishu'
  | 'sina'
  | 'carrier'
  | 'yahoo'
  | 'custom';

interface ProviderLogoProps {
  provider: string;
  size?: number;
}

export function ProviderLogo({ provider, size = 34 }: ProviderLogoProps) {
  const uid = useId().replace(/:/g, '');

  switch (provider) {
    case 'qq': {
      const radius = Math.max(5, Math.round(size * 0.265));
      return (
        <img
          src={qqMailIcon}
          alt=""
          aria-hidden="true"
          width={size}
          height={size}
          style={{
            width: size,
            height: size,
            borderRadius: radius,
            display: 'block',
            objectFit: 'cover',
            flexShrink: 0,
          }}
        />
      );
    }

    case '163':
      return (
        <svg
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="0 0 30 30"
          fill="none"
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
        >
          <rect width="30" height="30" rx="8" fill="#FC1E1E" />
          <path
            fillRule="evenodd"
            clipRule="evenodd"
            d="M21.1325 9.8379L19.4009 22.1391L19.367 22.3572C19.2986 22.7533 19.2244 22.9211 19.114 23.0884C18.9853 23.2837 18.8138 23.4327 18.6025 23.533C18.3912 23.6333 18.1862 23.6848 17.6224 23.6848H16.3522L18.0666 11.3857C18.1445 10.8268 18.2239 10.6307 18.3526 10.4352C18.4813 10.2397 18.6529 10.0904 18.8643 9.98994C19.0757 9.88949 19.2808 9.8379 19.8451 9.8379H21.1325ZM9.11738 9.8379L7.88726 18.5911L7.85343 18.8092C7.78507 19.2054 7.71088 19.3732 7.60053 19.5406C7.4718 19.7359 7.30025 19.885 7.08896 19.9853C6.89276 20.0784 6.70199 20.1295 6.22425 20.1363L4.83886 20.1371L6.06897 11.3839C6.14745 10.8255 6.22697 10.6297 6.3557 10.4344C6.48444 10.2391 6.65599 10.09 6.86728 9.9897L6.95851 9.94971C7.14447 9.87573 7.36413 9.8379 7.84746 9.8379H9.11738ZM12.337 6.29038H13.6244L11.8928 18.5916C11.8142 19.1499 11.7347 19.3457 11.606 19.5409C11.4772 19.7361 11.3057 19.8852 11.0944 19.9855C10.8831 20.0858 10.6782 20.1372 10.1143 20.1372H8.84412L10.5585 7.83814C10.6364 7.27927 10.7158 7.08322 10.8445 6.88772C10.9732 6.69222 11.1448 6.54288 11.3562 6.44242C11.5676 6.34197 11.7727 6.29038 12.337 6.29038ZM17.1279 9.8379L15.8977 18.5911L15.8639 18.8092C15.7955 19.2054 15.7214 19.3732 15.611 19.5406C15.4823 19.7359 15.3107 19.885 15.0994 19.9853C14.9032 20.0784 14.7125 20.1295 14.2347 20.1363L12.8493 20.1371L14.0795 11.3839C14.1579 10.8255 14.2374 10.6297 14.3662 10.4344C14.4949 10.2391 14.6665 10.09 14.8778 9.9897L14.969 9.94971C15.1549 9.87573 15.3746 9.8379 15.8579 9.8379H17.1279ZM25.1383 9.8379L23.9082 18.5911L23.8744 18.8092C23.806 19.2054 23.7318 19.3732 23.6215 19.5406C23.4928 19.7359 23.3212 19.885 23.1099 19.9853C22.9137 20.0784 22.7229 20.1295 22.2452 20.1363L20.8598 20.1371L22.0899 11.3839C22.1684 10.8255 22.2479 10.6297 22.3767 10.4344C22.5054 10.2391 22.677 10.09 22.8882 9.9897L22.9795 9.94971C23.1654 9.87573 23.3851 9.8379 23.8684 9.8379H25.1383Z"
            fill="white"
          />
        </svg>
      );

    case 'gmail': {
      const gSize = Math.round(size * 0.88);
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={gSize}
          height={gSize}
          viewBox="0 0 192 192"
        >
          <g fill="none">
            <path fill={`url(#${uid}-gm1)`} d="M146 44h38v110c0 6.627-5.373 12-12 12h-20a6 6 0 0 1-6-6z" />
            <path fill="#fc413d" d="M46 44H8v110c0 6.627 5.373 12 12 12h20a6 6 0 0 0 6-6z" />
            <path
              fill={`url(#${uid}-gm2)`}
              d="M39.226 30.456c-8.033-6.752-20.018-5.714-26.77 2.319c-6.752 8.032-5.714 20.017 2.319 26.77l76.078 63.949a8 8 0 0 0 10.295 0l76.078-63.95c8.032-6.752 9.07-18.737 2.318-26.77c-6.752-8.032-18.737-9.07-26.769-2.318L96 78.18z"
            />
            <defs>
              <linearGradient id={`${uid}-gm1`} x1="165" x2="165" y1="44" y2="166" gradientUnits="userSpaceOnUse">
                <stop stopColor="#60d673" />
                <stop offset=".17" stopColor="#42c868" />
                <stop offset=".39" stopColor="#0ebc5f" />
                <stop offset=".62" stopColor="#00a9bb" />
                <stop offset=".86" stopColor="#3c90ff" />
                <stop offset="1" stopColor="#3186ff" />
              </linearGradient>
              <linearGradient id={`${uid}-gm2`} x1="8" x2="184" y1="46.13" y2="46.13" gradientUnits="userSpaceOnUse">
                <stop offset=".08" stopColor="#ff63a0" />
                <stop offset=".3" stopColor="#fc413d" />
                <stop offset=".5" stopColor="#fc413d" />
                <stop offset=".65" stopColor="#fc413d" />
                <stop offset=".72" stopColor="#fc5c30" />
                <stop offset=".86" stopColor="#feb10c" />
                <stop offset=".91" stopColor="#fec700" />
                <stop offset=".96" stopColor="#ffdb0f" />
              </linearGradient>
            </defs>
          </g>
        </svg>
      );
    }

    case 'outlook':
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="60 90.4 570.02 539.67"
        >
          <defs>
            <linearGradient id={`${uid}-ol1`} x1="9.989" x2="30.932" y1="22.365" y2="9.375" gradientTransform="scale(15)" gradientUnits="userSpaceOnUse">
              <stop offset="0" stopColor="#20a7fa" />
              <stop offset=".4" stopColor="#3bd5ff" />
              <stop offset="1" stopColor="#c4b0ff" />
            </linearGradient>
            <linearGradient id={`${uid}-ol2`} x1="17.197" x2="28.856" y1="26.794" y2="8.126" gradientTransform="scale(15)" gradientUnits="userSpaceOnUse">
              <stop offset="0" stopColor="#165ad9" />
              <stop offset=".501" stopColor="#1880e5" />
              <stop offset="1" stopColor="#8587ff" />
            </linearGradient>
            <linearGradient id={`${uid}-ol3`} x1="25.701" x2="12.756" y1="27.048" y2="16.501" gradientTransform="scale(15)" gradientUnits="userSpaceOnUse">
              <stop offset=".237" stopColor="#448aff" stopOpacity="0" />
              <stop offset=".792" stopColor="#0032b1" stopOpacity=".2" />
            </linearGradient>
            <linearGradient id={`${uid}-ol4`} x1="24.053" x2="44.51" y1="31.11" y2="18.018" gradientTransform="scale(15)" gradientUnits="userSpaceOnUse">
              <stop offset="0" stopColor="#1a43a6" />
              <stop offset=".492" stopColor="#2052cb" />
              <stop offset="1" stopColor="#5f20cb" />
            </linearGradient>
            <linearGradient id={`${uid}-ol5`} x1="29.828" x2="17.397" y1="30.327" y2="19.571" gradientTransform="scale(15)" gradientUnits="userSpaceOnUse">
              <stop offset="0" stopColor="#0045b9" stopOpacity="0" />
              <stop offset=".67" stopColor="#0d1f69" stopOpacity=".2" />
            </linearGradient>
            <linearGradient id={`${uid}-ol6`} x1="41.998" x2="23.852" y1="29.943" y2="29.943" gradientTransform="scale(15)" gradientUnits="userSpaceOnUse">
              <stop offset="0" stopColor="#4dc4ff" />
              <stop offset=".196" stopColor="#0fafff" />
            </linearGradient>
            <linearGradient id={`${uid}-ol7`} x1="3.458" x2="20.929" y1="37.872" y2="37.86" gradientTransform="scale(15)" gradientUnits="userSpaceOnUse">
              <stop offset=".206" stopColor="#6ce0ff" />
              <stop offset=".535" stopColor="#50d5ff" stopOpacity="0" />
            </linearGradient>
            <radialGradient id={`${uid}-ol8`} cx="0" cy="0" r="1" fx="0" fy="0" gradientTransform="matrix(0 -405.04051 438.393 0 360.027 102.268)" gradientUnits="userSpaceOnUse">
              <stop offset=".568" stopColor="#275ff0" stopOpacity="0" />
              <stop offset=".992" stopColor="#002177" />
            </radialGradient>
            <radialGradient id={`${uid}-ol9`} cx="0" cy="0" r="1" fx="0" fy="0" gradientTransform="rotate(-45 897.061 -224.265)scale(173.58)" gradientUnits="userSpaceOnUse">
              <stop offset=".259" stopColor="#0060d1" stopOpacity=".4" />
              <stop offset=".908" stopColor="#0383f1" stopOpacity="0" />
            </radialGradient>
            <radialGradient id={`${uid}-ol10`} cx="0" cy="0" r="1" fx="0" fy="0" gradientTransform="rotate(-52.658 784.06 187.412)scale(589.22098 532.80602)" gradientUnits="userSpaceOnUse">
              <stop offset=".732" stopColor="#f4a7f7" stopOpacity="0" />
              <stop offset="1" stopColor="#f4a7f7" stopOpacity=".502" />
            </radialGradient>
            <radialGradient id={`${uid}-ol11`} cx="0" cy="0" r="1" fx="0" fy="0" gradientTransform="rotate(123.339 27.956 281.58)scale(310.88699 806.7885)" gradientUnits="userSpaceOnUse">
              <stop offset="0" stopColor="#49deff" />
              <stop offset=".724" stopColor="#29c3ff" />
            </radialGradient>
            <radialGradient id={`${uid}-ol12`} cx="0" cy="0" r="1" fx="0" fy="0" gradientTransform="rotate(46.924 -378.504 245.25)scale(315.927)" gradientUnits="userSpaceOnUse">
              <stop offset=".039" stopColor="#0091ff" />
              <stop offset=".919" stopColor="#183dad" />
            </radialGradient>
            <radialGradient id={`${uid}-ol13`} cx="0" cy="0" r="1" fx="0" fy="0" gradientTransform="matrix(0 168 -193.782 0 180 491.159)" gradientUnits="userSpaceOnUse">
              <stop offset=".558" stopColor="#0fa5f7" stopOpacity="0" />
              <stop offset="1" stopColor="#74c6ff" stopOpacity=".502" />
            </radialGradient>
          </defs>
          <path fill={`url(#${uid}-ol1)`} d="m463.984 140.145l-344.347 218.27l-29.614-46.72v-40.257a43.26 43.26 0 0 1 19.72-36.293L309.91 105.258c30.496-19.79 69.777-19.793 100.277-.008Zm0 0" />
          <path fill={`url(#${uid}-ol2)`} d="M407.102 103.34a91 91 0 0 1 3.082 1.914l156.214 101.332l-387.336 245.52l-59.437-93.77L403.895 177.8c26.925-17.102 28.105-55.57 3.207-74.461Zm0 0" />
          <path fill={`url(#${uid}-ol3)`} d="M407.102 103.34a91 91 0 0 1 3.082 1.914l156.214 101.332l-387.336 245.52l-59.437-93.77L403.895 177.8c26.925-17.102 28.105-55.57 3.207-74.461Zm0 0" />
          <path fill={`url(#${uid}-ol4)`} d="M333.602 498.988L179.066 452.11L507.63 243.836c27.672-17.54 27.601-57.938-.133-75.379l-1.48-.93l4.261 2.649l99.996 64.867a43.26 43.26 0 0 1 19.723 36.3v38.962Zm0 0" />
          <path fill={`url(#${uid}-ol5)`} d="M333.602 498.988L179.066 452.11L507.63 243.836c27.672-17.54 27.601-57.938-.133-75.379l-1.48-.93l4.261 2.649l99.996 64.867a43.26 43.26 0 0 1 19.723 36.3v38.962Zm0 0" />
          <path fill={`url(#${uid}-ol8)`} d="M410.188 105.25c-30.5-19.785-69.782-19.781-100.282.008L109.742 235.145a43.26 43.26 0 0 0-19.719 36.292v1.97a44.48 44.48 0 0 0 20.735 36.16l248.887 156.91L609.16 309.805a44.47 44.47 0 0 0 20.824-37.664v38.168l.008-38.965a43.28 43.28 0 0 0-19.722-36.301Zm0 0" />
          <path fill={`url(#${uid}-ol6)`} d="M315.77 630.05h220.449c51.777 0 93.75-41.972 93.75-93.75V272.14a44.48 44.48 0 0 1-20.82 37.665l-327.907 205.89a60.71 60.71 0 0 0-28.422 51.414c.004 34.762 28.184 62.942 62.95 62.942Zm0 0" />
          <path fill={`url(#${uid}-ol9)`} d="M315.77 630.05h220.449c51.777 0 93.75-41.972 93.75-93.75V272.14a44.48 44.48 0 0 1-20.82 37.665l-327.907 205.89a60.71 60.71 0 0 0-28.422 51.414c.004 34.762 28.184 62.942 62.95 62.942Zm0 0" />
          <path fill={`url(#${uid}-ol10)`} d="M315.77 630.05h220.449c51.777 0 93.75-41.972 93.75-93.75V272.14a44.48 44.48 0 0 1-20.82 37.665l-327.907 205.89a60.71 60.71 0 0 0-28.422 51.414c.004 34.762 28.184 62.942 62.95 62.942Zm0 0" />
          <path fill={`url(#${uid}-ol11)`} d="M405.402 630.035H183.738c-51.777 0-93.75-41.972-93.75-93.75v-264.34a44.47 44.47 0 0 0 20.754 37.621l327.582 206.52a61.74 61.74 0 0 1 28.809 52.226c-.004 34.09-27.64 61.723-61.73 61.723Zm0 0" />
          <path fill={`url(#${uid}-ol7)`} d="M405.402 630.035H183.738c-51.777 0-93.75-41.972-93.75-93.75v-264.34a44.47 44.47 0 0 0 20.754 37.621l327.582 206.52a61.74 61.74 0 0 1 28.809 52.226c-.004 34.09-27.64 61.723-61.73 61.723Zm0 0" />
          <path fill={`url(#${uid}-ol12)`} d="M108.75 345h142.5c26.926 0 48.75 21.824 48.75 48.75v142.5c0 26.926-21.824 48.75-48.75 48.75h-142.5C81.824 585 60 563.176 60 536.25v-142.5C60 366.824 81.824 345 108.75 345m0 0" />
          <path fill={`url(#${uid}-ol13)`} d="M108.75 345h142.5c26.926 0 48.75 21.824 48.75 48.75v142.5c0 26.926-21.824 48.75-48.75 48.75h-142.5C81.824 585 60 563.176 60 536.25v-142.5C60 366.824 81.824 345 108.75 345m0 0" />
          <path fill="#fff" d="M179.387 534c-19.848 0-36.137-6.21-48.875-18.625q-19.11-18.622-19.11-48.605c0-21.11 6.465-38.18 19.395-51.22Q150.195 396 181.594 396q29.67 0 48.297 18.715c12.484 12.476 18.726 28.93 18.726 49.351c0 20.985-6.469 37.899-19.398 50.75Q209.919 534 179.387 534m.574-26.352q16.225 0 26.117-11.082c6.594-7.386 9.89-17.664 9.89-30.824q-.002-20.577-9.6-32.031q-9.605-11.454-25.638-11.453q-16.517 0-26.597 11.824q-10.083 11.736-10.082 31.102q0 19.652 10.082 31.101q10.078 11.362 25.828 11.363m0 0" />
          <path fill="#fff" d="M179.332 535.848q-29.655.001-48.691-19.13c-12.688-12.753-19.036-29.398-19.036-49.929q0-32.525 19.325-52.61q19.324-20.09 50.601-20.09q29.555.002 48.114 19.227q18.654 19.23 18.652 50.7c0 21.55-6.442 38.93-19.32 52.129q-19.23 19.703-49.645 19.703m.57-27.067c10.778 0 19.453-3.797 26.02-11.383q9.853-11.384 9.851-31.664q0-21.138-9.562-32.902q-9.567-11.766-25.54-11.766q-16.457-.002-26.5 12.149c-6.694 8.031-10.042 18.683-10.042 31.945q0 20.185 10.043 31.95q10.043 11.67 25.73 11.671m0 0" />
        </svg>
      );

    case 'm365_edu': {
      const mSize = Math.round(size * 0.88);
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={mSize}
          height={mSize}
          viewBox="0 0 512 512"
        >
          <radialGradient id={`${uid}-m1`} cx="-90.407" cy="-6.401" r="11.637" gradientTransform="rotate(110.528 -1582.505 971.975)scale(33.3657 58.1966)" gradientUnits="userSpaceOnUse">
            <stop offset=".064" stopColor="#ae7fe2" />
            <stop offset="1" stopColor="#0078d4" />
          </radialGradient>
          <path fill={`url(#${uid}-m1)`} d="m210.4 11.9l-2.6 1.6q-6.3 3.8-11.7 8.4l7.5-5.3h64l11.6 88.1l-58.2 58.2l-58.2 40.4V250c0 32.6 17 62.8 44.9 79.6l61.3 37.1l-129.4 75.5h-25L68.2 414c-27.9-16.9-44.9-47.1-44.9-79.6V177.6c0-32.6 17-62.8 44.9-79.7l139.6-84.5c.9-.5 1.8-1 2.6-1.5" />
          <linearGradient id={`${uid}-m2`} x1="253.6" x2="198.2" y1="375.1" y2="279.3" gradientUnits="userSpaceOnUse">
            <stop offset="0" stopColor="#114a8b" />
            <stop offset="1" stopColor="#0078d4" stopOpacity="0" />
          </linearGradient>
          <path fill={`url(#${uid}-m2)`} d="m210.4 11.9l-2.6 1.6q-6.3 3.8-11.7 8.4l7.5-5.3h64l11.6 88.1l-58.2 58.2l-58.2 40.4V250c0 32.6 17 62.8 44.9 79.6l61.3 37.1l-129.4 75.5h-25L68.2 414c-27.9-16.9-44.9-47.1-44.9-79.6V177.6c0-32.6 17-62.8 44.9-79.7l139.6-84.5c.9-.5 1.8-1 2.6-1.5" />
          <radialGradient id={`${uid}-m3`} cx="-95.09" cy="32.254" r="11.637" gradientTransform="matrix(30.7198 -4.5183 2.9847 20.2925 2922.94 -684.46)" gradientUnits="userSpaceOnUse">
            <stop offset=".134" stopColor="#d59dff" />
            <stop offset="1" stopColor="#5e438f" />
          </radialGradient>
          <path fill={`url(#${uid}-m3)`} d="M349.1 197.8v52.1c0 32.6-17 62.8-44.9 79.6L164.6 414c-28.6 17.4-64.1 18-93.2 2l136.4 82.6c29.6 17.9 66.8 17.9 96.4 0L443.8 414c27.9-16.9 44.9-47.1 44.9-79.6v-37.7l-11.6-17.5z" />
          <linearGradient id={`${uid}-m4`} x1="389.7" x2="330.4" y1="232.5" y2="317.7" gradientUnits="userSpaceOnUse">
            <stop offset="0" stopColor="#493474" />
            <stop offset="1" stopColor="#8c66ba" stopOpacity="0" />
          </linearGradient>
          <path fill={`url(#${uid}-m4)`} d="M349.1 197.8v52.1c0 32.6-17 62.8-44.9 79.6L164.6 414c-28.6 17.4-64.1 18-93.2 2l136.4 82.6c29.6 17.9 66.8 17.9 96.4 0L443.8 414c27.9-16.9 44.9-47.1 44.9-79.6v-37.7l-11.6-17.5z" />
          <radialGradient id={`${uid}-m5`} cx="-123.182" cy="-9.402" r="11.637" gradientTransform="rotate(194.228 -1265.386 -274.623)scale(24.9228 41.9552)" gradientUnits="userSpaceOnUse">
            <stop offset=".058" stopColor="#50e6ff" />
            <stop offset="1" stopColor="#436dcd" />
          </radialGradient>
          <path fill={`url(#${uid}-m5)`} d="M443.8 97.9L304.2 13.4C275.5-4 239.8-4.5 210.6 11.8l-2.8 1.7a93.1 93.1 0 0 0-44.9 79.7v110.4l44.9-27.2c29.6-17.9 66.7-17.9 96.4 0l139.6 84.5c27 16.3 43.8 45.2 44.9 76.6c0-1 .1-2 .1-3.1V177.6c-.1-32.6-17.1-62.8-45-79.7" />
          <linearGradient id={`${uid}-m6`} x1="174.3" x2="261.7" y1="168.7" y2="168.7" gradientUnits="userSpaceOnUse">
            <stop offset="0" stopColor="#2d3f80" />
            <stop offset="1" stopColor="#436dcd" stopOpacity="0" />
          </linearGradient>
          <path fill={`url(#${uid}-m6)`} d="M443.8 97.9L304.2 13.4C275.5-4 239.8-4.5 210.6 11.8l-2.8 1.7a93.1 93.1 0 0 0-44.9 79.7v110.4l44.9-27.2c29.6-17.9 66.7-17.9 96.4 0l139.6 84.5c27 16.3 43.8 45.2 44.9 76.6c0-1 .1-2 .1-3.1V177.6c-.1-32.6-17.1-62.8-45-79.7" />
        </svg>
      );
    }

    case 'icloud':
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="0 0 36 36"
          fill="none"
        >
          <defs>
            <linearGradient id={`${uid}-ic`} x1="18" y1="0" x2="18" y2="36" gradientUnits="userSpaceOnUse">
              <stop offset="0%" stopColor="#38BDF8" />
              <stop offset="100%" stopColor="#0284C7" />
            </linearGradient>
          </defs>
          <rect width="36" height="36" rx="9" fill={`url(#${uid}-ic)`} />
          <path
            d="M11.6 25.2h13.1c2.7 0 4.8-2 4.8-4.5 0-2.2-1.6-4.1-3.8-4.4-.5-3.3-3.4-5.8-6.9-5.8-2.9 0-5.4 1.8-6.4 4.3-.4-.1-.8-.2-1.2-.2-2.7 0-4.7 2.1-4.7 4.8 0 3.2 2.2 5.8 5.1 5.8z"
            fill="#FFFFFF"
          />
        </svg>
      );

    case 'aliyun':
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="0 0 36 36"
          fill="none"
        >
          <defs>
            <linearGradient id={`${uid}-ali`} x1="4" y1="4" x2="32" y2="32" gradientUnits="userSpaceOnUse">
              <stop offset="0%" stopColor="#FF8A00" />
              <stop offset="100%" stopColor="#FF5500" />
            </linearGradient>
          </defs>
          <rect width="36" height="36" rx="9" fill={`url(#${uid}-ali)`} />
          <path
            d="M12.4 11.5h-2.1c-2.2 0-3.8 1.6-3.8 3.8v5.4c0 2.2 1.6 3.8 3.8 3.8h2.1v-2.6h-1.8c-.9 0-1.5-.6-1.5-1.5v-4.8c0-.9.6-1.5 1.5-1.5h1.8v-2.6zm11.2 0v2.6h1.8c.9 0 1.5.6 1.5 1.5v4.8c0 .9-.6 1.5-1.5 1.5h-1.8v2.6h2.1c2.2 0 3.8-1.6 3.8-3.8v-5.4c0-2.2-1.6-3.8-3.8-3.8h-2.1zM13.6 16.7h8.8v2.6h-8.8v-2.6z"
            fill="#FFFFFF"
          />
        </svg>
      );

    case 'exmail_qq':
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="0 0 36 36"
          fill="none"
        >
          <defs>
            <linearGradient id={`${uid}-ex`} x1="0" y1="0" x2="36" y2="36" gradientUnits="userSpaceOnUse">
              <stop offset="0%" stopColor="#2563EB" />
              <stop offset="100%" stopColor="#1D4ED8" />
            </linearGradient>
          </defs>
          <rect width="36" height="36" rx="9" fill={`url(#${uid}-ex)`} />
          <rect x="7" y="10.5" width="22" height="15" rx="2.8" fill="#FFFFFF" fillOpacity="0.96" />
          <path d="M8.5 12.2L18 19.2l9.5-7" stroke="#1D4ED8" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" />
          <circle cx="27" cy="25" r="4.2" fill="#38BDF8" stroke="#1D4ED8" strokeWidth="1.4" />
        </svg>
      );

    case 'feishu':
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="0 0 36 36"
          fill="none"
        >
          <rect width="36" height="36" rx="9" fill="#ECFEFF" />
          <path d="M9.5 11.2L26.8 8.8l-7.2 9.4-10.1-7z" fill="#00D6B9" />
          <path d="M9.5 11.2l10.1 7-4.8 8.8-5.3-15.8z" fill="#14B8A6" />
          <path d="M19.6 18.2l7.2-9.4-3.1 14.7-8.9 3.5 4.8-8.8z" fill="#2563EB" />
        </svg>
      );

    case 'sina':
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="0 0 36 36"
          fill="none"
        >
          <rect width="36" height="36" rx="9" fill="#E6162D" />
          <ellipse cx="18" cy="19.5" rx="9.8" ry="6.8" fill="#FFFFFF" />
          <circle cx="18" cy="19.5" r="3.6" fill="#0D1017" />
          <circle cx="19.2" cy="18.3" r="1.1" fill="#FFFFFF" />
          <path d="M23.2 10.6c2.2.5 3.9 2.2 4.3 4.4" stroke="#FDE047" strokeWidth="2.1" strokeLinecap="round" />
          <path d="M24.2 7.8c3.3.7 5.8 3.2 6.4 6.5" stroke="#FDE047" strokeWidth="1.9" strokeLinecap="round" strokeOpacity="0.85" />
        </svg>
      );

    case 'carrier':
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="0 0 36 36"
          fill="none"
        >
          <defs>
            <linearGradient id={`${uid}-car`} x1="0" y1="0" x2="36" y2="36" gradientUnits="userSpaceOnUse">
              <stop offset="0%" stopColor="#10B981" />
              <stop offset="100%" stopColor="#0284C7" />
            </linearGradient>
          </defs>
          <rect width="36" height="36" rx="9" fill={`url(#${uid}-car)`} />
          <rect x="7" y="10.5" width="22" height="15" rx="2.8" fill="#FFFFFF" />
          <path d="M8.8 12.4L18 19l9.2-6.6" stroke="#059669" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" />
        </svg>
      );

    case 'yahoo':
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={size}
          height={size}
          viewBox="0 0 36 36"
          fill="none"
        >
          <rect width="36" height="36" rx="9" fill="#6001D2" />
          <path
            d="M10.2 11.2h3.7l3.2 6.5 3.1-6.5h3.6l-5 9.6v4.6h-3.5v-4.6l-5.1-9.6z"
            fill="#FFFFFF"
          />
          <circle cx="25.8" cy="23.7" r="1.9" fill="#FFFFFF" />
          <path d="M26.7 11.2h-2.9l.5 9.2h1.9l.5-9.2z" fill="#FFFFFF" />
        </svg>
      );

    default: {
      const cSize = Math.round(size * 0.94);
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={cSize}
          height={cSize}
          viewBox="0 0 48 48"
        >
          <g fill="none">
            <path fill="#367af2" d="M4 15.42v18.33A6.25 6.25 0 0 0 10.25 40h27.5A6.25 6.25 0 0 0 44 33.75V15.5L24.582 25.724a1.25 1.25 0 0 1-1.168-.002z" />
            <path fill={`url(#${uid}-c1)`} d="M4 15.42v18.33A6.25 6.25 0 0 0 10.25 40h27.5A6.25 6.25 0 0 0 44 33.75V15.5L24.582 25.724a1.25 1.25 0 0 1-1.168-.002z" />
            <path fill={`url(#${uid}-c2)`} d="M4 15.42v18.33A6.25 6.25 0 0 0 10.25 40h27.5A6.25 6.25 0 0 0 44 33.75V15.5L24.582 25.724a1.25 1.25 0 0 1-1.168-.002z" />
            <path fill={`url(#${uid}-c3)`} fillOpacity=".75" d="M4 15.42v18.33A6.25 6.25 0 0 0 10.25 40h27.5A6.25 6.25 0 0 0 44 33.75V15.5L24.582 25.724a1.25 1.25 0 0 1-1.168-.002z" />
            <path fill={`url(#${uid}-c4)`} fillOpacity=".7" d="M4 15.42v18.33A6.25 6.25 0 0 0 10.25 40h27.5A6.25 6.25 0 0 0 44 33.75V15.5L24.582 25.724a1.25 1.25 0 0 1-1.168-.002z" />
            <path fill={`url(#${uid}-c5)`} d="M4.02 13.747A6.25 6.25 0 0 1 10.25 8h27.5A6.25 6.25 0 0 1 44 14.25v1.38L24.582 25.854a1.25 1.25 0 0 1-1.168-.002L4 15.551V14.25q0-.254.02-.503" />
            <defs>
              <linearGradient id={`${uid}-c1`} x1="31" x2="39.662" y1="19.5" y2="40.944" gradientUnits="userSpaceOnUse">
                <stop offset=".199" stopColor="#0094f0" stopOpacity="0" />
                <stop offset=".431" stopColor="#0094f0" />
              </linearGradient>
              <linearGradient id={`${uid}-c2`} x1="18.286" x2="7.955" y1="18.008" y2="41.831" gradientUnits="userSpaceOnUse">
                <stop offset=".191" stopColor="#0094f0" stopOpacity="0" />
                <stop offset=".431" stopColor="#0094f0" />
              </linearGradient>
              <linearGradient id={`${uid}-c3`} x1="34.547" x2="36.228" y1="30.084" y2="42.272" gradientUnits="userSpaceOnUse">
                <stop stopColor="#2764e7" stopOpacity="0" />
                <stop offset="1" stopColor="#2764e7" />
              </linearGradient>
              <linearGradient id={`${uid}-c4`} x1="30.191" x2="33.258" y1="18.439" y2="43.244" gradientUnits="userSpaceOnUse">
                <stop offset=".533" stopColor="#ff6ce8" stopOpacity="0" />
                <stop offset="1" stopColor="#ff6ce8" />
              </linearGradient>
              <linearGradient id={`${uid}-c5`} x1="15.883" x2="28.057" y1="2.275" y2="34.261" gradientUnits="userSpaceOnUse">
                <stop stopColor="#6ce0ff" />
                <stop offset=".462" stopColor="#29c3ff" />
                <stop offset="1" stopColor="#4894fe" />
              </linearGradient>
            </defs>
          </g>
        </svg>
      );
    }
  }
}
