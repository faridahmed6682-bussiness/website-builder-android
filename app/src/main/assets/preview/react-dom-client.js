import {ReactDOMClient} from './react-bundle.js';
const M = ReactDOMClient.default && Object.keys(ReactDOMClient.default).length ? ReactDOMClient.default : ReactDOMClient;
export default M;
export const createRoot = M.createRoot;
export const hydrateRoot = M.hydrateRoot;
export const version = M.version;
