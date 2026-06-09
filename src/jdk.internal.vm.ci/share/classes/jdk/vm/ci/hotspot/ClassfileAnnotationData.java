/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package jdk.vm.ci.hotspot;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Executable;

import static jdk.vm.ci.hotspot.HotSpotJVMCIRuntime.runtime;

final class ClassfileAnnotationData {
    private static final int DECLARED_ANNOTATIONS = 0;
    private static final int PARAMETER_ANNOTATIONS = 1;
    private static final int TYPE_ANNOTATIONS = 2;
    private static final int ANNOTATION_MEMBER_VALUE = 3;

    private ClassfileAnnotationData() {
    }

    static byte[] getRawAnnotationBytes(char containerTag, Object container, int fieldOrRecordComponentIndex, int category) {
        try {
            return switch (containerTag) {
                case 't' -> classAttribute(asJavaClass((HotSpotResolvedObjectTypeImpl) container), attributeName(category));
                case 'm' -> methodAttribute((HotSpotResolvedJavaMethodImpl) container, attributeName(category));
                case 'f' -> fieldAttribute((HotSpotResolvedObjectTypeImpl) container, fieldOrRecordComponentIndex, attributeName(category));
                case 'r' -> recordComponentAttribute((HotSpotResolvedObjectTypeImpl) container, fieldOrRecordComponentIndex, attributeName(category));
                default -> null;
            };
        } catch (Throwable t) {
            return null;
        }
    }

    private static String attributeName(int category) {
        return switch (category) {
            case DECLARED_ANNOTATIONS -> "RuntimeVisibleAnnotations";
            case PARAMETER_ANNOTATIONS -> "RuntimeVisibleParameterAnnotations";
            case TYPE_ANNOTATIONS -> "RuntimeVisibleTypeAnnotations";
            case ANNOTATION_MEMBER_VALUE -> "AnnotationDefault";
            default -> null;
        };
    }

    private static Class<?> asJavaClass(HotSpotResolvedObjectTypeImpl klass) {
        return runtime().reflection.asObject((HotSpotObjectConstantImpl) klass.getJavaMirror(), Class.class);
    }

    private static ClassFile classFile(Class<?> clazz) throws IOException {
        String resourceName = clazz.getName();
        int dot = resourceName.lastIndexOf('.');
        resourceName = resourceName.substring(dot + 1) + ".class";
        try (InputStream in = clazz.getResourceAsStream(resourceName)) {
            if (in == null) {
                return null;
            }
            return new ClassFile(in.readAllBytes());
        }
    }

    private static byte[] classAttribute(Class<?> clazz, String attrName) throws IOException {
        if (attrName == null) {
            return null;
        }
        ClassFile cf = classFile(clazz);
        return cf == null ? null : cf.classAttribute(attrName);
    }

    private static byte[] methodAttribute(HotSpotResolvedJavaMethodImpl method, String attrName) throws IOException {
        if (attrName == null) {
            return null;
        }
        Class<?> holder = asJavaClass(method.getDeclaringClass());
        ClassFile cf = classFile(holder);
        if (cf == null) {
            return null;
        }
        String name = method.getName();
        String descriptor = method.getSignature().toMethodDescriptor();
        return cf.methodAttribute(name, descriptor, attrName);
    }

    private static byte[] fieldAttribute(HotSpotResolvedObjectTypeImpl holder, int fieldIndex, String attrName) throws IOException {
        if (attrName == null) {
            return null;
        }
        ClassFile cf = classFile(asJavaClass(holder));
        if (cf == null) {
            return null;
        }
        HotSpotResolvedObjectTypeImpl.FieldInfo fi = holder.getFieldInfo(fieldIndex);
        return cf.fieldAttribute(fi.getName(holder), fi.getSignature(holder), attrName);
    }

    private static byte[] recordComponentAttribute(HotSpotResolvedObjectTypeImpl holder, int componentIndex, String attrName) throws IOException {
        if (attrName == null) {
            return null;
        }
        ClassFile cf = classFile(asJavaClass(holder));
        return cf == null ? null : cf.recordComponentAttribute(componentIndex, attrName);
    }

    private static final class ClassFile {
        private final byte[] bytes;
        private final String[] utf8;
        private int pos;

        ClassFile(byte[] bytes) throws IOException {
            this.bytes = bytes;
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            if (in.readInt() != 0xCAFEBABE) {
                throw new IOException("bad magic");
            }
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            int cpCount = in.readUnsignedShort();
            utf8 = new String[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = in.readUTF();
                    case 3, 4 -> in.skipBytes(4);
                    case 5, 6 -> { in.skipBytes(8); i++; }
                    case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                    case 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                    case 15 -> in.skipBytes(3);
                    default -> throw new IOException("bad cp tag " + tag);
                }
            }
            pos = bytes.length - in.available();
        }

        private int u1() { return bytes[pos++] & 0xFF; }
        private int u2() { int v = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF); pos += 2; return v; }
        private int u4() { int v = ((bytes[pos] & 0xFF) << 24) | ((bytes[pos + 1] & 0xFF) << 16) | ((bytes[pos + 2] & 0xFF) << 8) | (bytes[pos + 3] & 0xFF); pos += 4; return v; }
        private void skip(int n) { pos += n; }
        private String utf8(int index) { return index == 0 ? null : utf8[index]; }

        byte[] classAttribute(String attrName) {
            resetAfterConstantPool();
            skip(6); // access_flags, this_class, super_class
            skipInterfaces();
            skipMembers(); // fields
            skipMembers(); // methods
            return findAttributeInCurrentAttributeTable(attrName);
        }

        byte[] fieldAttribute(String name, String descriptor, String attrName) {
            resetAfterConstantPool();
            skip(6);
            skipInterfaces();
            int fields = u2();
            for (int i = 0; i < fields; i++) {
                skip(2); // access
                String n = utf8(u2());
                String d = utf8(u2());
                byte[] a = findAttributeInCurrentAttributeTable(attrName);
                if (name.equals(n) && descriptor.equals(d)) {
                    return a;
                }
            }
            return null;
        }

        byte[] methodAttribute(String name, String descriptor, String attrName) {
            resetAfterConstantPool();
            skip(6);
            skipInterfaces();
            skipMembers();
            int methods = u2();
            for (int i = 0; i < methods; i++) {
                skip(2);
                String n = utf8(u2());
                String d = utf8(u2());
                byte[] a = findAttributeInCurrentAttributeTable(attrName);
                if (name.equals(n) && descriptor.equals(d)) {
                    return a;
                }
            }
            return null;
        }

        byte[] recordComponentAttribute(int componentIndex, String attrName) {
            resetAfterConstantPool();
            skip(6);
            skipInterfaces();
            skipMembers();
            skipMembers();
            int attrs = u2();
            for (int i = 0; i < attrs; i++) {
                String name = utf8(u2());
                int len = u4();
                if ("Record".equals(name)) {
                    int end = pos + len;
                    int components = u2();
                    for (int c = 0; c < components; c++) {
                        skip(4); // name_index, descriptor_index
                        byte[] a = findAttributeInCurrentAttributeTable(attrName);
                        if (c == componentIndex) {
                            pos = end;
                            return a;
                        }
                    }
                    pos = end;
                } else {
                    skip(len);
                }
            }
            return null;
        }

        private void resetAfterConstantPool() {
            // Re-parse just enough to position after the constant pool.
            pos = 8;
            int cpCount = u2();
            for (int i = 1; i < cpCount; i++) {
                int tag = u1();
                switch (tag) {
                    case 1 -> skip(u2());
                    case 3, 4 -> skip(4);
                    case 5, 6 -> { skip(8); i++; }
                    case 7, 8, 16, 19, 20 -> skip(2);
                    case 9, 10, 11, 12, 17, 18 -> skip(4);
                    case 15 -> skip(3);
                    default -> throw new RuntimeException("bad cp tag " + tag);
                }
            }
        }

        private void skipInterfaces() {
            int n = u2();
            skip(n * 2);
        }

        private void skipMembers() {
            int n = u2();
            for (int i = 0; i < n; i++) {
                skip(6); // access/name/descriptor
                skipAttributeTable();
            }
        }

        private void skipAttributeTable() {
            int attrs = u2();
            for (int j = 0; j < attrs; j++) {
                skip(2);
                skip(u4());
            }
        }

        private byte[] findAttributeInCurrentAttributeTable(String attrName) {
            byte[] result = null;
            int attrs = u2();
            for (int j = 0; j < attrs; j++) {
                String name = utf8(u2());
                int len = u4();
                if (attrName.equals(name)) {
                    result = new byte[len];
                    System.arraycopy(bytes, pos, result, 0, len);
                }
                skip(len);
            }
            return result;
        }
    }
}
