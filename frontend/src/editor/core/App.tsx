import { Suspense, lazy } from "react";
import { Routes, Route } from "react-router-dom";
import { AppProviders } from "@editor/components/AppProviders";
import { PlatformProviders } from "@editor/components/PlatformProviders";
import { PublicRouteProviders } from "@editor/components/PublicRouteProviders";
import { AppFrame } from "@editor/components/layout/AppFrame";
import { AppLayout } from "@editor/components/AppLayout";
import { LoadingFallback } from "@editor/components/shared/LoadingFallback";
import { AppRoot } from "@editor/components/layout/AppRoot";
import Onboarding from "@editor/components/onboarding/Onboarding";

const MobileScannerPage = lazy(() => import("@editor/pages/MobileScannerPage"));
const MobileSignPage = lazy(() => import("@editor/pages/MobileSignPage"));
const Batch1PlatformPage = lazy(
  () => import("@editor/features/batch1/Batch1PlatformPage"),
);
const Batch2PlatformPage = lazy(
  () => import("@editor/features/batch2/Batch2PlatformPage"),
);
const Batch3PlatformPage = lazy(
  () => import("@editor/features/batch3/Batch3PlatformPage"),
);
const Batch4PlatformPage = lazy(
  () => import("@editor/features/batch4/Batch4PlatformPage"),
);
const Batch5PlatformPage = lazy(
  () => import("@editor/features/batch5/Batch5PlatformPage"),
);
const Batch6PlatformPage = lazy(
  () => import("@editor/features/batch6/Batch6PlatformPage"),
);
const Batch7PlatformPage = lazy(
  () => import("@editor/features/batch7/Batch7PlatformPage"),
);
const Batch8PlatformPage = lazy(
  () => import("@editor/features/batch8/Batch8PlatformPage"),
);
const Batch9PlatformPage = lazy(
  () => import("@editor/features/batch9/Batch9PlatformPage"),
);
const Batch10PlatformPage = lazy(
  () => import("@editor/features/batch10/Batch10PlatformPage"),
);
const Batch11PlatformPage = lazy(
  () => import("@editor/features/batch11/Batch11PlatformPage"),
);
const Batch12PlatformPage = lazy(
  () => import("@editor/features/batch12/Batch12PlatformPage"),
);
const Batch13PlatformPage = lazy(
  () => import("@editor/features/batch13/Batch13PlatformPage"),
);
const Batch14PlatformPage = lazy(
  () => import("@editor/features/batch14/Batch14PlatformPage"),
);
const Batch15PlatformPage = lazy(
  () => import("@editor/features/batch15/Batch15PlatformPage"),
);
const Batch16PlatformPage = lazy(
  () => import("@editor/features/batch16/Batch16PlatformPage"),
);

// Import global styles
import "@editor/styles/tailwind.css";
import "@editor/styles/cookieconsent.css";
import "@editor/styles/index.css";

// Import file ID debugging helpers (development only)
import "@editor/utils/fileIdSafety";

export default function App() {
  return (
    <Suspense fallback={<LoadingFallback />}>
      <Routes>
        {/* Mobile scanner route - no backend needed, pure P2P WebRTC */}
        <Route
          path="/mobile-scanner"
          element={
            <PublicRouteProviders>
              <MobileScannerPage />
            </PublicRouteProviders>
          }
        />

        {/* Mobile signature drawing - reached from the Sign tool QR code */}
        <Route
          path="/mobile-sign"
          element={
            <PublicRouteProviders>
              <MobileSignPage />
            </PublicRouteProviders>
          }
        />

        <Route
          path="/platform/batch1/*"
          element={
            <PublicRouteProviders>
              <Batch1PlatformPage />
            </PublicRouteProviders>
          }
        />

        <Route
          path="/platform/batch2/*"
          element={
            <PublicRouteProviders>
              <Batch2PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 3 interactive CRUD control plane */}
        <Route
          path="/platform/batch3/*"
          element={
            <PublicRouteProviders>
              <Batch3PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 4 interactive CRUD control plane */}
        <Route
          path="/platform/batch4/*"
          element={
            <PublicRouteProviders>
              <Batch4PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 5 interactive CRUD control plane */}
        <Route
          path="/platform/batch5/*"
          element={
            <PublicRouteProviders>
              <Batch5PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 6 interactive CRUD control plane */}
        <Route
          path="/platform/batch6/*"
          element={
            <PublicRouteProviders>
              <Batch6PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 7 interactive CRUD control plane */}
        <Route
          path="/platform/batch7/*"
          element={
            <PublicRouteProviders>
              <Batch7PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 8 interactive CRUD control plane */}
        <Route
          path="/platform/batch8/*"
          element={
            <PublicRouteProviders>
              <Batch8PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 9 interactive CRUD control plane */}
        <Route
          path="/platform/batch9/*"
          element={
            <PublicRouteProviders>
              <Batch9PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 10 interactive CRUD control plane */}
        <Route
          path="/platform/batch10/*"
          element={
            <PublicRouteProviders>
              <Batch10PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 11 interactive CRUD control plane */}
        <Route
          path="/platform/batch11/*"
          element={
            <PublicRouteProviders>
              <Batch11PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 12 interactive CRUD control plane */}
        <Route
          path="/platform/batch12/*"
          element={
            <PublicRouteProviders>
              <Batch12PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 13 interactive CRUD control plane */}
        <Route
          path="/platform/batch13/*"
          element={
            <PublicRouteProviders>
              <Batch13PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 14 interactive CRUD control plane */}
        <Route
          path="/platform/batch14/*"
          element={
            <PublicRouteProviders>
              <Batch14PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 15 interactive CRUD control plane */}
        <Route
          path="/platform/batch15/*"
          element={
            <PublicRouteProviders>
              <Batch15PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* R43 Platform Batch 16 interactive CRUD control plane */}
        <Route
          path="/platform/batch16/*"
          element={
            <PublicRouteProviders>
              <Batch16PlatformPage />
            </PublicRouteProviders>
          }
        />

        {/* The app, under a shared frame so the rail renders once outside it. */}
        <Route
          element={
            <PlatformProviders>
              <AppFrame />
            </PlatformProviders>
          }
        >
          {/* Everything else is the editor. */}
          <Route
            path="*"
            element={
              <AppProviders>
                <AppLayout>
                  <AppRoot />
                  <Onboarding />
                </AppLayout>
              </AppProviders>
            }
          />
        </Route>
      </Routes>
    </Suspense>
  );
}
