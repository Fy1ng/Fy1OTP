import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import { ToastApp } from './ToastApp';
import './styles.css';

const isDesktopToast =
  typeof window !== 'undefined' &&
  new URLSearchParams(window.location.search).get('view') === 'desktop-toast';

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    {isDesktopToast ? <ToastApp /> : <App />}
  </StrictMode>
);
