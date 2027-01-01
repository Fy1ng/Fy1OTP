import { useId } from 'react';
import qqMailIcon from '../assets/providers/qqmail.png';
import aliyunIcon from '../assets/providers/aliyun.png';
import qiye163Icon from '../assets/providers/qiye163.png';
import feishuIcon from '../assets/providers/feishu.png';
import m139Icon from '../assets/providers/m139.png';
import m189Icon from '../assets/providers/m189.png';

export type ProviderId =
  | 'qq'
  | '163'
  | 'gmail'
  | 'outlook'
  | 'icloud'
  | 'yahoo'
  | 'm365_edu'
  | 'aliyun'
  | 'exmail_qq'
  | 'qiye_163'
  | 'feishu'
  | 'sina'
  | 'carrier'
  | 'custom';

interface ProviderLogoProps {
  provider: string;
  size?: number;
}

export function ProviderLogo({ provider, size = 34 }: ProviderLogoProps) {
  const uid = useId().replace(/:/g, '');

  switch (provider) {
    case 'qq':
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
            display: 'block',
            objectFit: 'contain',
            flexShrink: 0,
          }}
        />
      );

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

    case 'icloud': {
      const iSize = Math.round(size * 0.94);
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={iSize}
          height={iSize}
          viewBox="0 0 512 512"
        >
          <defs>
            <linearGradient
              id={`${uid}-ic`}
              x1="8151.554"
              x2="2841.913"
              y1="-5021.914"
              y2="-4948.677"
              gradientTransform="matrix(.09676 0 0 -.09676 -274.31 -225.56)"
              gradientUnits="userSpaceOnUse"
            >
              <stop offset="0" stopColor="#3e82f4" />
              <stop offset="1" stopColor="#93dcf7" />
            </linearGradient>
          </defs>
          <path
            fill={`url(#${uid}-ic)`}
            d="M293.6 91.5c-50.2.1-96.4 27.3-120.9 71.1c-10.4-5-21.7-7.7-33.3-7.7c-37.3.1-69 27.2-75 64C25.4 235.2 0 273.4 0 315.7c.1 57.9 47 104.8 105 104.8c4.4 0 8.8-.4 13.2-.9h291.7c1.5.1 3.1.2 4.6.2s2.9-.1 4.4-.2h7v-.6c49.2-5.8 86.2-47.7 86.2-97.4v-.2c-.1-47.1-33.5-87.4-79.5-96.2c-2.9-74.6-64.3-133.8-139-133.7"
          />
        </svg>
      );
    }

    case 'yahoo': {
      const ySize = Math.round(size * 0.88);
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={ySize}
          height={ySize}
          viewBox="0 0 512 512"
        >
          <path
            fill="#7d2eff"
            d="m0 140.9l106 249.5l-38.6 90h94.3l141.1-339.5h-93.7l-56.8 143.4l-56-143.4zM407.4 31.6l-93.2 223.8h105L512 31.6zm-65.6 245.3c-32.2 0-58.3 26.1-58.3 58.3s26.1 58.3 58.3 58.3s58.3-26.1 58.3-58.3s-26.1-58.3-58.3-58.3"
          />
        </svg>
      );
    }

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

    case 'aliyun': {
      const aSize = Math.round(size * 0.94);
      return (
        <img
          src={aliyunIcon}
          alt=""
          aria-hidden="true"
          width={aSize}
          height={aSize}
          style={{
            width: aSize,
            height: aSize,
            display: 'block',
            objectFit: 'contain',
            flexShrink: 0,
          }}
        />
      );
    }

    case 'exmail_qq': {
      const eSize = Math.round(size * 0.96);
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={eSize}
          height={eSize}
          viewBox="0 0 40 40"
          fill="none"
        >
          <path
            d="M5.5 11.2C5.5 9.4 7.7 8.5 9 9.7L20 19.6L31 9.7C32.3 8.5 34.5 9.4 34.5 11.2V28.8C34.5 30.6 32.3 31.5 31 30.3L23.2 23.2"
            stroke="#1E80F0"
            strokeWidth="3.4"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
          <path
            d="M5.5 11.2V28.8C5.5 30.6 7.7 31.5 9 30.3L16.8 23.2"
            stroke="#1E80F0"
            strokeWidth="3.4"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
          <path
            d="M9.6 10.2L20 19.6L30.4 10.2"
            stroke="#38A3FF"
            strokeWidth="3.4"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </svg>
      );
    }

    case 'qiye_163':
      return (
        <img
          src={qiye163Icon}
          alt=""
          aria-hidden="true"
          width={size}
          height={size}
          style={{
            width: size,
            height: size,
            display: 'block',
            objectFit: 'contain',
            flexShrink: 0,
          }}
        />
      );

    case 'feishu': {
      const fSize = Math.round(size * 0.94);
      return (
        <img
          src={feishuIcon}
          alt=""
          aria-hidden="true"
          width={fSize}
          height={fSize}
          style={{
            width: fSize,
            height: fSize,
            display: 'block',
            objectFit: 'contain',
            flexShrink: 0,
          }}
        />
      );
    }

    case 'sina': {
      const sSize = Math.round(size * 0.92);
      return (
        <svg
          aria-hidden="true"
          style={{ display: 'block', flexShrink: 0 }}
          xmlns="http://www.w3.org/2000/svg"
          width={sSize}
          height={sSize}
          viewBox="0 0 24 24"
        >
          <path
            fill="#e6162d"
            d="M10.098 20.323c-3.977.391-7.414-1.406-7.672-4.02c-.259-2.609 2.759-5.047 6.74-5.441c3.979-.394 7.413 1.404 7.671 4.018c.259 2.6-2.759 5.049-6.737 5.439zM9.05 17.219c-.384.616-1.208.884-1.829.602c-.612-.279-.793-.991-.406-1.593c.379-.595 1.176-.861 1.793-.601c.622.263.82.972.442 1.592m1.27-1.627c-.141.237-.449.353-.689.253c-.236-.09-.313-.361-.177-.586c.138-.227.436-.346.672-.24c.239.09.315.36.18.601zm.176-2.719c-1.893-.493-4.033.45-4.857 2.118c-.836 1.704-.026 3.591 1.886 4.21c1.983.64 4.318-.341 5.132-2.179c.8-1.793-.201-3.642-2.161-4.149m7.563-1.224c-.346-.105-.57-.18-.405-.615c.375-.977.42-1.804 0-2.404c-.781-1.112-2.915-1.053-5.364-.03c0 0-.766.331-.571-.271c.376-1.217.315-2.224-.27-2.809c-1.338-1.337-4.869.045-7.888 3.08C1.309 10.87 0 13.273 0 15.348c0 3.981 5.099 6.395 10.086 6.395c6.536 0 10.888-3.801 10.888-6.82c0-1.822-1.547-2.854-2.915-3.284zm1.908-5.092a3.1 3.1 0 0 0-2.96-.962a.786.786 0 0 0-.616.932a.79.79 0 0 0 .932.602a1.51 1.51 0 0 1 1.442.465c.376.421.466.977.316 1.473a.786.786 0 0 0 .51.992a.813.813 0 0 0 .992-.512a3.11 3.11 0 0 0-.646-3.035zm2.418-2.195c-1.576-1.757-3.905-2.419-6.054-1.968a.91.91 0 0 0-.706 1.081a.91.91 0 0 0 1.082.707a4.5 4.5 0 0 1 4.296 1.383a4.53 4.53 0 0 1 .947 4.416a.91.91 0 0 0 .586 1.157c.479.165.991-.104 1.157-.586a6.39 6.39 0 0 0-1.338-6.235z"
          />
        </svg>
      );
    }

    case 'carrier': {
      const backSize = Math.round(size * 0.54);
      const frontSize = Math.round(size * 0.70);
      return (
        <span
          aria-hidden="true"
          style={{
            position: 'relative',
            display: 'block',
            width: size,
            height: size,
            flexShrink: 0,
          }}
        >
          <img
            src={m189Icon}
            alt=""
            width={backSize}
            height={backSize}
            style={{
              position: 'absolute',
              right: 0,
              top: 0,
              width: backSize,
              height: backSize,
              borderRadius: Math.max(4, Math.round(backSize * 0.24)),
              objectFit: 'cover',
              display: 'block',
              boxShadow: '0 1px 2px rgba(13, 16, 23, 0.14)',
            }}
          />
          <span
            style={{
              position: 'absolute',
              left: 0,
              bottom: 0,
              width: frontSize,
              height: frontSize,
              borderRadius: Math.max(5, Math.round(frontSize * 0.22)),
              background: '#FFFFFF',
              padding: 1.5,
              boxSizing: 'border-box',
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              boxShadow: '0 1px 3px rgba(13, 16, 23, 0.14)',
            }}
          >
            <img
              src={m139Icon}
              alt=""
              style={{
                width: '100%',
                height: '100%',
                objectFit: 'contain',
                display: 'block',
              }}
            />
          </span>
        </span>
      );
    }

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
