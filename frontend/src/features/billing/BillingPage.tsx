import type { AuthUser } from "../../api/authApi";
import type { FeatureAvailability } from "../../config/featureFlags";
import AdminBillingDashboard from "./AdminBillingDashboard";
import UserBillingPage from "./UserBillingPage";

type Props = {
  user: AuthUser;
  featureAvailability: FeatureAvailability;
};

export default function BillingPage({ user, featureAvailability }: Props) {
  if (user.role === "ADMIN") {
    return <AdminBillingDashboard />;
  }

  return (
    <UserBillingPage
      featureAvailability={featureAvailability}
    />
  );
}
