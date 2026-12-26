import { assetPath } from "utils/basePath";

export default function ConductorLogo() {
  return (
    <img
      src={assetPath("/conductorLogo.png")}
      alt="Conductor"
      style={{
        height: 45,
        marginRight: 30,
      }}
    />
  );
}
