// jsx-dev-runtime shim: the bundled React is a production
// build, so its jsxDEV export is undefined and any module
// importing react/jsx-dev-runtime would crash calling it.
// Delegate to the production jsx runtime instead.
import { Fragment, jsx, jsxs } from "./jsx-runtime.js";

export { Fragment, jsx, jsxs };
export function jsxDEV(type, props, key) {
  return jsx(type, props, key);
}
export default { Fragment, jsx, jsxs, jsxDEV };
