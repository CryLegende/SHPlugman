package org.Cry_Legende.sHPlugman;

import com.google.inject.AbstractModule;
import com.google.inject.name.Names;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.event.EventManager;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.plugin.PluginManager;
import com.velocitypowered.api.proxy.ProxyServer;

import java.util.List;

/**
 * Module Guice commun à tous les plugins, le même que Velocity donne au démarrage : le proxy, ses trois gestionnaires,
 * et le conteneur de chaque plugin chargé depuis un jar sous {@code @Named("id")}.
 */
final class ModuleCommun extends AbstractModule {

    private final ProxyServer proxy;
    private final List<PluginContainer> conteneurs;

    ModuleCommun(ProxyServer proxy, List<PluginContainer> conteneurs) {
        this.proxy = proxy;
        this.conteneurs = conteneurs;
    }

    @Override
    protected void configure() {
        bind(ProxyServer.class).toInstance(proxy);
        bind(PluginManager.class).toInstance(proxy.getPluginManager());
        bind(EventManager.class).toInstance(proxy.getEventManager());
        bind(CommandManager.class).toInstance(proxy.getCommandManager());
        for (PluginContainer conteneur : conteneurs) {
            bind(PluginContainer.class).annotatedWith(Names.named(conteneur.getDescription().getId()))
                .toInstance(conteneur);
        }
    }
}
