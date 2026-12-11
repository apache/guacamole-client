/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.guacamole.auth.mysql;

import com.google.inject.Binder;
import com.google.inject.Module;
import com.google.inject.name.Names;
import java.io.File;
import java.util.Properties;
import java.util.TimeZone;
import org.apache.guacamole.GuacamoleException;
import org.apache.guacamole.auth.mysql.conf.MySQLDriver;
import org.apache.guacamole.auth.mysql.conf.MySQLEnvironment;
import org.apache.guacamole.auth.mysql.conf.MySQLGuacamoleProperties;
import org.apache.guacamole.auth.mysql.conf.MySQLSSLMode;
import org.apache.guacamole.properties.CaseSensitivity;
import org.mybatis.guice.datasource.helper.JdbcHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Guice module which configures MySQL-specific injections.
 */
public class MySQLAuthenticationProviderModule implements Module {

    /**
     * Logger for this class.
     */
    private static final Logger LOGGER = LoggerFactory.getLogger(MySQLAuthenticationProviderModule.class);
    
    /**
     * MyBatis-specific configuration properties.
     */
    private final Properties myBatisProperties = new Properties();

    /**
     * MySQL-specific driver configuration properties.
     */
    private final Properties driverProperties = new Properties();
    
    /**
     * The MySQL-compatible driver that should be used to talk to the database
     * server.
     */
    private MySQLDriver mysqlDriver;
    
    /**
     * Creates a new MySQL authentication provider module that configures
     * driver and MyBatis properties using the given environment.
     *
     * @param environment
     *     The environment to use when configuring MyBatis and the underlying
     *     JDBC driver.
     *
     * @throws GuacamoleException
     *     If a required property is missing, or an error occurs while parsing
     *     a property.
     */
    public MySQLAuthenticationProviderModule(MySQLEnvironment environment)
            throws GuacamoleException {

        // Set the MySQL-specific properties for MyBatis.
        myBatisProperties.setProperty("mybatis.environment.id", "guacamole");
        myBatisProperties.setProperty("JDBC.host", environment.getMySQLHostname());
        myBatisProperties.setProperty("JDBC.port", String.valueOf(environment.getMySQLPort()));
        myBatisProperties.setProperty("JDBC.schema", environment.getMySQLDatabase());
        myBatisProperties.setProperty("JDBC.autoCommit", "false");
        myBatisProperties.setProperty("mybatis.pooled.pingEnabled", "true");
        myBatisProperties.setProperty("mybatis.pooled.pingQuery", "SELECT 1");

        // Override MyBatis connection pool defaults only where configured
        Integer poolMaxActive = environment.getMySQLPoolMaxActive();
        if (poolMaxActive != null) {

            // A pool without any active connections cannot serve queries
            if (poolMaxActive < 1)
                LOGGER.warn("Ignoring \"{}\" value of {}, as it must be at "
                        + "least 1. The default will be used instead.",
                        MySQLGuacamoleProperties.MYSQL_POOL_MAX_ACTIVE.getName(), poolMaxActive);

            else
                myBatisProperties.setProperty("mybatis.pooled.maximumActiveConnections",
                        poolMaxActive.toString());

        }

        Integer poolMaxIdle = environment.getMySQLPoolMaxIdle();
        if (poolMaxIdle != null)
            myBatisProperties.setProperty("mybatis.pooled.maximumIdleConnections",
                    poolMaxIdle.toString());

        Integer poolPingNotUsedFor = environment.getMySQLPoolPingNotUsedFor();
        if (poolPingNotUsedFor != null)
            myBatisProperties.setProperty("mybatis.pooled.pingConnectionsNotUsedFor",
                    poolPingNotUsedFor.toString());

        // Set whether public key retrieval from the server is allowed
        driverProperties.setProperty("allowPublicKeyRetrieval",
            environment.getMYSQLAllowPublicKeyRetrieval() ? "true" : "false");

        // Use UTF-8 in database
        driverProperties.setProperty("characterEncoding", "UTF-8");

        // Allow use of multiple statements within a single query
        driverProperties.setProperty("allowMultiQueries", "true");
        
        // Set the SSL mode to use when conncting
        MySQLSSLMode sslMode = environment.getMySQLSSLMode();
        driverProperties.setProperty("sslMode", sslMode.getDriverValue());
        
        // For compatibility, set legacy useSSL property when SSL is disabled.
        if (sslMode == MySQLSSLMode.DISABLED)
            driverProperties.setProperty("useSSL", "false");
        // For compatibility, set legacy useSSL property when SSL is eisabled.(Required for mariadb connector/j)
        else
            driverProperties.setProperty("useSSL", "true");

        // Check other SSL settings and set as required
        File trustStore = environment.getMySQLSSLTrustStore();
        if (trustStore != null)
            driverProperties.setProperty("trustCertificateKeyStoreUrl",
                    trustStore.toURI().toString());
        
        String trustPassword = environment.getMySQLSSLTrustPassword();
        if (trustPassword != null)
            driverProperties.setProperty("trustCertificateKeyStorePassword",
                    trustPassword);
        
        File clientStore = environment.getMySQLSSLClientStore();
        if (clientStore != null)
            driverProperties.setProperty("clientCertificateKeyStoreUrl",
                    clientStore.toURI().toString());
        
        String clientPassword = environment.getMYSQLSSLClientPassword();
        if (clientPassword != null)
            driverProperties.setProperty("clientCertificateKeyStorePassword",
                    clientPassword);

        // Get the MySQL-compatible driver to use.
        mysqlDriver = environment.getMySQLDriver();

        // Set the path to the server public key, if any
        // Note that the property name casing is slightly different for MySQL
        // and MariaDB drivers. See
        // https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-security.html#cj-conn-prop_serverRSAPublicKeyFile
        // and https://mariadb.com/kb/en/about-mariadb-connector-j/#infrequently-used-parameters
        String publicKeyFile = environment.getMYSQLServerRSAPublicKeyFile();
        if (publicKeyFile != null)
            driverProperties.setProperty(
                mysqlDriver == MySQLDriver.MYSQL
                    ? "serverRSAPublicKeyFile" : "serverRsaPublicKeyFile",
                publicKeyFile);

        // If timezone is present, set it.
        TimeZone serverTz = environment.getServerTimeZone();
        if (serverTz != null)
            driverProperties.setProperty("serverTimezone", serverTz.getID());
        
        // Check for case sensitivity and warn admin
        if (environment.getCaseSensitivity() != CaseSensitivity.DISABLED)
            LOGGER.warn("The MySQL module is currently configured to support "
                    + "case-sensitive username and/or group name comparisons, "
                    + "however, the default collations for MySQL databases do "
                    + "not support case-sensitive string comparisons. If you "
                    + "want identifiers within Guacamole to be treated as "
                    + "case-sensitive, further database configuration may be "
                    + "required.");

    }

    @Override
    public void configure(Binder binder) {

        // Check which MySQL-compatible driver is in use
        switch(mysqlDriver) {
            
            // Bind MySQL-specific properties
            case MYSQL:
                JdbcHelper.MySQL.configure(binder);
                break;
                
            // Bind MariaDB-specific properties
            case MARIADB:
                JdbcHelper.MariaDB.configure(binder);
                break;
                
            default:
                throw new UnsupportedOperationException(
                    "A driver has been specified that is not supported by this module."
                );
        }

        // Bind MyBatis properties
        Names.bindProperties(binder, myBatisProperties);

        // Bind JDBC driver properties
        binder.bind(Properties.class)
            .annotatedWith(Names.named("JDBC.driverProperties"))
            .toInstance(driverProperties);

    }

}
