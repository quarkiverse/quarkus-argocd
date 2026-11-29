package io.quarkiverse.argocd.deployment.devservices;

import io.quarkus.builder.item.SimpleBuildItem;

/**
 * A build item that represents the information required to connect to an Argocd dev service.
 * <p>
 * The Dev Service is started after the build steps have been executed: the build item only carries what is known from the
 * configuration. The admin password is published, when the service is started, as the property
 * {@code quarkus.argocd.devservices.admin-password}.
 */
public final class ArgocdDevServiceInfoBuildItem extends SimpleBuildItem {

    private final String hostName;
    private final int hostPort;
    private final boolean portForwardEnabled;
    private final String version;

    private final String adminUsername;

    public ArgocdDevServiceInfoBuildItem(String hostName, int hostPort, boolean portForwardEnabled, String version,
            String adminUsername) {
        this.hostName = hostName;
        this.hostPort = hostPort;
        this.portForwardEnabled = portForwardEnabled;
        this.version = version;
        this.adminUsername = adminUsername;
    }

    public int hostPort() {
        return hostPort;
    }

    public String host() {
        return hostName;
    }

    public boolean portForwardEnabled() {
        return portForwardEnabled;
    }

    public String version() {
        return version;
    }

    public String adminUsername() {
        return adminUsername;
    }
}
