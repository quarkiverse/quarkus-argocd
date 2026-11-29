package io.quarkiverse.argocd.deployment.devservices;

import java.util.List;
import java.util.Map;

import org.jboss.logging.Logger;

import io.quarkiverse.argocd.deployment.ArgoCDProcessor;
import io.quarkus.deployment.IsNormal;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.annotations.BuildSteps;
import io.quarkus.deployment.builditem.DevServicesResultBuildItem;
import io.quarkus.deployment.dev.devservices.DevServicesConfig;
import io.quarkus.kubernetes.client.spi.KubernetesDevServiceRequestBuildItem;

@BuildSteps(onlyIfNot = IsNormal.class, onlyIf = { DevServicesConfig.Enabled.class })
public class ArgocdExtensionProcessor {
    private static final Logger LOG = Logger.getLogger(ArgocdExtensionProcessor.class);

    // Properties published by the Kubernetes Dev Service once the cluster is started
    private static final String KUBERNETES_CLIENT_API_SERVER_URL = "quarkus.kubernetes-client.api-server-url";
    private static final String KUBERNETES_CLIENT_CA_CERT_DATA = "quarkus.kubernetes-client.ca-cert-data";
    private static final String KUBERNETES_CLIENT_CLIENT_CERT_DATA = "quarkus.kubernetes-client.client-cert-data";
    private static final String KUBERNETES_CLIENT_CLIENT_KEY_DATA = "quarkus.kubernetes-client.client-key-data";

    @BuildStep
    void requestKube(ArgocdDevServiceConfig config,
            BuildProducer<KubernetesDevServiceRequestBuildItem> kubeDevServiceRequest) {
        if (config.enabled()) {
            kubeDevServiceRequest.produce(
                    // Specify the type of the kind test container to launch and enable its launch
                    new KubernetesDevServiceRequestBuildItem(config.clusterType()));
        }
    }

    /**
     * Register the Argo CD Dev Service.
     * <p>
     * The Kubernetes Dev Service starts its cluster lazily, after the build steps have been executed. Argo CD is consequently
     * installed by a {@link ArgocdDevService} which is started as soon as the coordinates of the cluster are available.
     */
    @BuildStep
    public DevServicesResultBuildItem deployArgocd(ArgocdDevServiceConfig argoConfig) {
        if (!argoConfig.enabled()) {
            LOG.debug("Not starting the Dev Service for Argo CD, as it has been disabled in the config.");
            return null;
        }

        return DevServicesResultBuildItem.owned()
                .feature(ArgoCDProcessor.FEATURE)
                .serviceConfig(serviceConfig(argoConfig))
                .startable(() -> new ArgocdDevService(argoConfig))
                .dependsOnConfig(KUBERNETES_CLIENT_API_SERVER_URL, ArgocdDevService::setApiServerUrl)
                .dependsOnConfig(KUBERNETES_CLIENT_CA_CERT_DATA, ArgocdDevService::setCaCertData)
                .dependsOnConfig(KUBERNETES_CLIENT_CLIENT_CERT_DATA, ArgocdDevService::setClientCertData)
                .dependsOnConfig(KUBERNETES_CLIENT_CLIENT_KEY_DATA, ArgocdDevService::setClientKeyData)
                // TODO: To be reviewed in order to pass argocd parameters for the service consuming the extension
                .configProvider(Map.of(
                        "quarkus.argocd.devservices.controller-namespace", ArgocdDevService::getControlPlaneNamespace,
                        "quarkus.argocd.devservices.admin-password", ArgocdDevService::getAdminPassword,
                        "quarkus.argocd.devservices.kube-config", ArgocdDevService::getKubeConfig))
                .build();
    }

    @BuildStep
    ArgocdDevServiceInfoBuildItem devServiceInfo(ArgocdDevServiceConfig argoConfig) {
        if (!argoConfig.enabled()) {
            return null;
        }
        return new ArgocdDevServiceInfoBuildItem(
                argoConfig.hostName(),
                Integer.parseInt(argoConfig.hostPort()),
                argoConfig.ingress().portForwardEnabled(),
                argoConfig.version(),
                "admin");
    }

    /**
     * The values identifying the Dev Service: the service is restarted when one of them changes.
     */
    private static List<Object> serviceConfig(ArgocdDevServiceConfig argoConfig) {
        return List.of(
                argoConfig.version(),
                argoConfig.controlPlaneNamespace(),
                argoConfig.clusterType(),
                argoConfig.hostName(),
                argoConfig.hostPort(),
                argoConfig.timeOut(),
                argoConfig.debugEnabled(),
                argoConfig.ingress().version(),
                argoConfig.ingress().portForwardEnabled());
    }
}
