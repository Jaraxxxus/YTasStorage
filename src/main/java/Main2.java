import java.io.File;
import java.io.IOException;
import java.lang.reflect.Array;
import java.util.ArrayList;

public class Main2 {
    public static void main(String[] args) {
        //Decoder.decode();
        Encoder encoder = new Encoder(new File("C:\\Users\\Jaraxxxus\\Downloads\\123.torrent"),  64);
        ArrayList<Integer> arrayList = null;
        try {
            arrayList = encoder.getEncodedArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        boolean isTail = false;
        char character = 0;
        StringBuilder stringBuilder = new StringBuilder();
        for (int i = 0; i < arrayList.size(); i++) {
            if (!isTail) {
                character = (char) (character + arrayList.get(i));
                isTail = true;
            } else {
                character = (char) (character + arrayList.get(i));
                isTail = false;
                stringBuilder.append(character);
                character = 0;
            }
        }

        ArrayList<Integer> encodedData = arrayList;
        System.out.println(arrayList.size());
        StringBuilder decodedString = new StringBuilder();
        while (!encodedData.isEmpty()) {
            int value1 = encodedData.remove(0);
            int value2 = encodedData.remove(0);

            int decodedValue = value1 * 64 + value2;
            if (decodedValue != -4) {
                decodedString.append((char) decodedValue);
            } else {
                break;  // -4 indicates the end of encoded data
            }
        }


        System.out.println(decodedString.toString());

    }
}
