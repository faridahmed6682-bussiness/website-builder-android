import {JsxRuntime} from './react-bundle.js';
const M = JsxRuntime.default && Object.keys(JsxRuntime.default).length ? JsxRuntime.default : JsxRuntime;
export default M;
export const Fragment = M.Fragment;
export const jsx = M.jsx;
export const jsxs = M.jsxs;
