import {ReactDOM, ReactDOMClient} from './react-bundle.js';
const M = ReactDOM.default && Object.keys(ReactDOM.default).length ? ReactDOM.default : ReactDOM;
const C = ReactDOMClient.default && Object.keys(ReactDOMClient.default).length ? ReactDOMClient.default : ReactDOMClient;
export default M;
export const __DOM_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE = M.__DOM_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE;
export const browser = M.browser;
export const createPortal = M.createPortal;
export const flushSync = M.flushSync;
export const preconnect = M.preconnect;
export const prefetchDNS = M.prefetchDNS;
export const preinit = M.preinit;
export const preinitModule = M.preinitModule;
export const preload = M.preload;
export const preloadModule = M.preloadModule;
export const requestFormReset = M.requestFormReset;
export const unstable_batchedUpdates = M.unstable_batchedUpdates;
export const useFormState = M.useFormState;
export const useFormStatus = M.useFormStatus;
export const version = M.version;
// Forgiving re-exports: generated code often imports createRoot
// from "react-dom" instead of "react-dom/client"; a missing
// named export would be a link-time blank page.
export const createRoot = M.createRoot || C.createRoot;
export const hydrateRoot = M.hydrateRoot || C.hydrateRoot;
