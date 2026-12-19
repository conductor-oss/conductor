import { ROUTER_BASENAME } from "utils/basePath";
import { createBrowserRouter } from "react-router";
import { getRoutes } from "./routes";

// React Router strips the configured basename from location paths, so route
// definitions and path-based feature checks keep using root-relative paths.
export const router = createBrowserRouter(getRoutes(), {
  basename: ROUTER_BASENAME,
});
