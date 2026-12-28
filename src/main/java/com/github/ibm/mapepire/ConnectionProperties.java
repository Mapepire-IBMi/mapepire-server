package com.github.ibm.mapepire;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import com.github.theprez.jcmdutils.StringUtils;

/**
 * An ordered set of JDBC connection properties.
 * <p>
 * The properties given to a constructor are kept in the order they were given, and a property added later
 * with {@link #set(String, String)} goes at the end. A property replaces an earlier one of the same name, so
 * a name appears only once. The replacement takes the position of the new property, not of the one it
 * replaced.
 * <p>
 * Property names are matched exactly, so they are case-sensitive: {@code Block Size} and {@code block size}
 * are different properties, and both would be in the set. Surrounding whitespace is removed from names and
 * values when they are added, but not from a name passed to {@link #getProperty(String)} or
 * {@link #isPropertySpecified(String)}.
 * <p>
 * The set can be changed with {@link #set(String, String)}, and it is not synchronized. The getters that
 * return a string or a {@link Properties} object return a copy that does not change when the set does.
 * <p>
 * This class does not override {@link #toString()}, because the properties may include credentials.
 */
public final class ConnectionProperties {

    private final Map<String, String> m_properties = new LinkedHashMap<String, String>();

    /**
     * Creates a set of properties from a string. Entries without a {@code name=value} form, and entries with
     * an empty name, are skipped.
     *
     * @param _properties
     *            semicolon-delimited {@code name=value} pairs, or {@code null} for none
     */
    public ConnectionProperties(final String _properties) {
        if (StringUtils.isNonEmpty(_properties)) {
            for (final String pair : _properties.split(";")) {
                final String[] keyValue = pair.split("=", 2);
                if (2 == keyValue.length) {
                    set(keyValue[0], keyValue[1]);
                }
            }
        }
    }

    /**
     * Creates a set of properties from a {@link Properties} object. A {@link Properties} object has no
     * defined order, so the properties are added in the order it iterates them. Entries that are not strings
     * are skipped.
     *
     * @param _properties
     *            the properties to add, or {@code null} for none
     */
    public ConnectionProperties(final Properties _properties) {
        if (null != _properties) {
            for (final String name : _properties.stringPropertyNames()) {
                set(name, _properties.getProperty(name));
            }
        }
    }

    /**
     * Creates a copy of another set of properties. The copy has the same properties in the same order, and
     * changing it does not change the original, or the other way around.
     *
     * @param _other
     *            the properties to copy, or {@code null} for none
     */
    public ConnectionProperties(final ConnectionProperties _other) {
        if (null != _other) {
            m_properties.putAll(_other.m_properties);
        }
    }

    /**
     * Creates an empty set of properties.
     */
    public ConnectionProperties() {
    }

    /**
     * Adds a property at the end of the set, replacing any existing property with exactly the same name,
     * including its case. Surrounding whitespace is removed from the name and the value. Does nothing if the
     * name is empty after that.
     *
     * @param _name
     *            the property name
     * @param _value
     *            the property value
     * @throws NullPointerException
     *             if the name or the value is {@code null}
     */
    public void set(final String _name, final String _value) {
        final String name = _name.trim();
        if (StringUtils.isEmpty(name)) {
            return;
        }
        m_properties.remove(name);
        m_properties.put(name, _value.trim());
    }

    /**
     * Returns whether a property is in the set, whatever its value, which may be empty.
     *
     * @param _name
     *            the property name; matched exactly, including its case and any surrounding whitespace
     * @return {@code true} if the set contains a property with exactly this name
     */
    public boolean isPropertySpecified(final String _name) {
        return m_properties.containsKey(_name);
    }

    /**
     * Returns the value of a property.
     *
     * @param _name
     *            the property name; matched exactly, including its case and any surrounding whitespace
     * @return the value, or {@code null} if there is no such property
     */
    public String getProperty(final String _name) {
        return m_properties.get(_name);
    }

    /**
     * Returns the properties in JDBC connection string format, in order, for example
     * {@code naming=system;secure=true}.
     *
     * @return semicolon-delimited {@code name=value} pairs, without a leading or trailing semicolon
     */
    public String getJdbcString() {
        return getJdbcString(null);
    }

    /**
     * Returns the properties in JDBC connection string format, with default properties for any that this set
     * does not specify. The defaults come first, followed by the properties of this set in their order. A
     * default is left out when this set has a property with exactly the same name, including its case. A
     * {@link Properties} object has no defined order, so the defaults are in the order it iterates them. The
     * names and values of the defaults are used as they are, so they must not contain {@code ;} or, in a
     * name, {@code =}.
     *
     * @param _defaults
     *            the default properties, or {@code null} for none; it is not modified
     * @return semicolon-delimited {@code name=value} pairs, without a leading or trailing semicolon
     */
    public String getJdbcString(final Properties _defaults) {
        final StringBuilder ret = new StringBuilder();
        if (null != _defaults) {
            for (final String name : _defaults.stringPropertyNames()) {
                if (!m_properties.containsKey(name)) {
                    append(ret, name, _defaults.getProperty(name));
                }
            }
        }
        for (final Map.Entry<String, String> entry : m_properties.entrySet()) {
            append(ret, entry.getKey(), entry.getValue());
        }
        return ret.toString();
    }

    /**
     * Appends a {@code name=value} pair to a JDBC connection string, after a semicolon unless it is the first.
     *
     * @param _jdbcString
     *            the connection string being built
     * @param _name
     *            the property name
     * @param _value
     *            the property value
     */
    private static void append(final StringBuilder _jdbcString, final String _name, final String _value) {
        if (_jdbcString.length() > 0) {
            _jdbcString.append(';');
        }
        _jdbcString.append(_name).append('=').append(_value);
    }

    /**
     * Returns the properties as a new {@link Properties} object. A {@link Properties} object has no defined
     * order, so the order of this set is not preserved in it.
     *
     * @return a new object that the caller may modify without affecting this one
     */
    public Properties getProperties() {
        return getProperties(null);
    }

    /**
     * Returns the properties as a new {@link Properties} object, with default properties for any that this
     * set does not specify. A default is used only when this set has no property with exactly the same name,
     * including its case. The defaults are copied into the result, not linked to it, so every property is in
     * the result itself. A {@link Properties} object has no defined order, so the order of this set is not
     * preserved in it.
     *
     * @param _defaults
     *            the default properties, or {@code null} for none; it is not modified
     * @return a new object that the caller may modify without affecting this one or {@code _defaults}
     */
    public Properties getProperties(final Properties _defaults) {
        final Properties ret = new Properties();
        if (null != _defaults) {
            for (final String name : _defaults.stringPropertyNames()) {
                ret.setProperty(name, _defaults.getProperty(name));
            }
        }
        for (final Map.Entry<String, String> entry : m_properties.entrySet()) {
            ret.setProperty(entry.getKey(), entry.getValue());
        }
        return ret;
    }
}
