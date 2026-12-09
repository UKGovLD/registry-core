/******************************************************************
 * File:        DBUserStore.java
 * Created by:  Dave Reynolds
 * Created on:  7 Apr 2013
 *
 * (c) Copyright 2013, Epimorphics Limited
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *****************************************************************/

package com.epimorphics.registry.security;

import com.epimorphics.appbase.core.App;
import com.epimorphics.appbase.core.Shutdown;
import com.epimorphics.appbase.core.Startup;
import com.epimorphics.util.EpiException;
import org.apache.jena.atlas.web.TypedInputStream;
import org.apache.jena.riot.system.streammgr.StreamManager;
import org.apache.shiro.lang.util.ByteSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class DBUserStore extends BaseUserStore implements UserStore, Shutdown, Startup {
    static final Logger log = LoggerFactory.getLogger( DBUserStore.class );

    public static final String DATABASE_PARAM = "dbfile";
    public static final String SYSTEM_HOME_PARAM = "home";
    public static final String SYSTEM_HOME_PROP = "derby.system.home";
    public static final String DATABASE_SCHEMA = "userdbinit.sql";

    protected static final String driver = "org.apache.derby.jdbc.EmbeddedDriver";
    protected static final String protocol = "jdbc:derby:";

    protected Connection conn;
    
    protected String home;

    public void setHome(String home) {
        this.home = home;
        System.setProperty(SYSTEM_HOME_PROP, home);
    }
    
    public void setDbfile(String dbName) {
        try {
            Class.forName(driver).getDeclaredConstructor().newInstance();
            conn = DriverManager.getConnection(protocol + dbName + ";create=true");
        } catch (Exception e) {
            log.error("*** Security configuration error ***", e);
        }
    }
    
    @Override
    public void startup(App app) {
        require(home, SYSTEM_HOME_PROP);
        require(conn, DATABASE_PARAM);
    }
    
    protected boolean initstore() {
        if (conn != null) {
            try {
                ResultSet tables = conn.getMetaData().getTables(null, null, null, new String[]{"TABLE"});
                boolean exists = tables.next();
                tables.close();

                if (!exists) {
                    startTransaction();
                    String schema;
                    try (TypedInputStream input = StreamManager.get().openOrNull(DATABASE_SCHEMA)) {
                        schema = new String(input.readAllBytes());
                    }
                    Statement s = conn.createStatement();
                    for (String statement : schema.split(";")) {
                        String sql = statement.trim();
                        if (!sql.isEmpty() && ! sql.startsWith("--")) {
                            s.execute(statement);
                        }
                    }
                    commit();
                }
                return ! exists;
            } catch (Exception e) {
                log.error("Failed to access security database", e);
            }
        }
        return false;
    }

    protected void startTransaction() {
        try {
            conn.setAutoCommit(false);
        } catch (SQLException e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    protected void commit() {
        try {
            conn.commit();
        } catch (SQLException e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public boolean doRegister(UserInfo user) {
        if (getRecord(user.getOpenid()) != null) {
            return false;
        }
        try {
            UserRecord record = new UserRecord(user.getOpenid(), user.getName());
            record.initSalt();
            PreparedStatement ps = conn.prepareStatement("INSERT INTO USERS VALUES (?, ?, ?, ?, ?, ?)");
            ps.setString(1, record.id);
            ps.setString(2, record.name);
            ps.setString(3, record.salt);
            ps.setNull(4, Types.VARCHAR);
            ps.setNull(5, Types.BIGINT);
            ps.setNull(6, Types.VARCHAR);
            ps.executeUpdate();
            commit();
            return true;
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    protected UserRecord getRecord(String id) {
        try {
            PreparedStatement s = conn.prepareStatement("SELECT NAME, SALT, PASSWORD, TIMEOUT, ROLE FROM USERS WHERE ID=?");
            s.setString(1, id);
            ResultSet rs = s.executeQuery();
            if (rs.next()) {
                UserRecord record = new UserRecord(id, rs.getString(1));
                record.salt = rs.getString(2);
                record.password = rs.getString(3);
                record.timeout = rs.getLong(4);
                record.role = rs.getString(5);
                rs.close();
                return record;
            }
            rs.close();
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
        return null;
    }

    protected Set<RegPermission> permissionsFor(String id) {
        try {
            PreparedStatement s = conn.prepareStatement("SELECT ACTION, PATH FROM PERMISSIONS WHERE ID=?");
            s.setString(1, id);
            Set<RegPermission> permissions = new HashSet<RegPermission>();
            ResultSet rs = s.executeQuery();
            while (rs.next()) {
                permissions.add( new RegPermission(rs.getString(1), rs.getString(2)) );
            }
            rs.close();
            return permissions;
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public RegAuthorizationInfo getPermissions(String id) {
        RegAuthorizationInfo auth = new RegAuthorizationInfo();
        auth.addAllPermissions( permissionsFor(id) );
        auth.addAllPermissions( permissionsFor(AUTH_USER_ID) );
        String role = getRecord(id).role;
        if (role != null) {
            auth.addRole( role );
        }
        return auth;
    }

    @Override
    public void doAddPermision(String id, RegPermission permission) {
        try {
            PreparedStatement s = conn.prepareStatement("INSERT INTO PERMISSIONS VALUES (?, ?, ?)");
            s.setString(1, id);
            s.setString(2, permission.getActionString());
            s.setString(3, permission.getPath());
            s.executeUpdate();
            commit();
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public void doRemovePermission(String id, String path) {
        try {
            PreparedStatement s = conn.prepareStatement("DELETE FROM PERMISSIONS WHERE ID=? AND PATH=?");
            s.setString(1, id);
            s.setString(2, path);
            s.executeUpdate();
            commit();
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public void doUnregister(String id) {
        try {
            PreparedStatement s = conn.prepareStatement("DELETE FROM USERS WHERE ID=?");
            s.setString(1, id);
            s.executeUpdate();
            commit();
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public void doSetCredentials(String id, ByteSource credentials, int minstolive) {
        try {
            UserRecord record = getRecord(id);
            if (record == null) {
                throw new EpiException("No such user");
            }
            record.setPassword(credentials, minstolive);

            PreparedStatement s = conn.prepareStatement("UPDATE USERS SET PASSWORD=?, TIMEOUT=? WHERE ID=?");
            s.setString(3, id);
            s.setString(1, record.password);
            s.setLong(2, record.timeout);
            s.executeUpdate();
            commit();
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public void doRemoveCredentials(String id) {
        try {
            PreparedStatement s = conn.prepareStatement("UPDATE USERS SET PASSWORD=? WHERE ID=?");
            s.setString(2, id);
            s.setNull(1, Types.VARCHAR);
            s.executeUpdate();
            commit();
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public void doSetRole(String id, String role) {
        try {
            PreparedStatement s = conn.prepareStatement("UPDATE USERS SET ROLE=? WHERE ID=?");
            s.setString(2, id);
            if (role == null) {
                s.setNull(1, Types.VARCHAR);
            } else {
                s.setString(1, role);
            }
            s.executeUpdate();
            commit();
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public List<UserPermission> authorizedOn(String path) {
        List<UserPermission> matches = new ArrayList<UserPermission>();
        try {
            scanForAuthorizations(path, matches);
            // Might also need to scan for case where path is an item rather than entity
            if(path.matches(".*/[^_][^/]+$")) {
                String itemPath = path.replaceAll("/([^_][^/]+)$", "/_$1");
                scanForAuthorizations(itemPath, matches);
            }
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
        return matches;
    }

    private void scanForAuthorizations(String path, List<UserPermission> matches) throws SQLException {
        PreparedStatement s = conn.prepareStatement("SELECT DISTINCT USERS.ID, USERS.NAME, PERMISSIONS.ACTION FROM PERMISSIONS JOIN USERS ON PERMISSIONS.ID = USERS.ID WHERE PATH = ?");
        s.setString(1, path);
        ResultSet rs = s.executeQuery();
        while (rs.next()) {
            UserInfo user = new UserInfo(rs.getString(1), rs.getString(2));
            String permissions = rs.getString(3);
            matches.add( new UserPermission(user, permissions) );
        }
        rs.close();
    }

    @Override
    public List<UserInfo> listUsers(String match) {
        return userlist("NAME LIKE ?", "%" + match + "%");
    }

    @Override
    public List<UserInfo> listAdminUsers() {
        return userlist("ROLE=?", RegAuthorizationInfo.ADMINSTRATOR_ROLE);
    }

    private List<UserInfo> userlist(String query, String arg) {
        try {
            PreparedStatement s = conn.prepareStatement("SELECT ID, NAME FROM USERS WHERE " + query + " ORDER BY NAME");
            s.setString(1, arg);
            List<UserInfo> matches = new ArrayList<UserInfo>();
            ResultSet rs = s.executeQuery();
            while (rs.next()) {
                matches.add( new UserInfo(rs.getString(1), rs.getString(2)) );
            }
            rs.close();
            return matches;
        } catch (Exception e) {
            log.error("Failed to access security database", e);
            throw new EpiException(e);
        }
    }

    @Override
    public void shutdown() {
        try {
            DriverManager.getConnection("jdbc:derby:;shutdown=true");
        } catch (SQLException se) {
            if (( (se.getErrorCode() == 50000)
                    && ("XJ015".equals(se.getSQLState()) ))) {
                // we got the expected exception
                log.info("User database shut down normally");
            } else {
                log.error("Failed to shut down user database cleanly - {} (err={}, state={})", se.getMessage(), se.getErrorCode(), se.getSQLState(), se);
            }
        } catch (Exception e) {
            log.error("Problem shutting down user database - {}", e, e);
        }
    }

}